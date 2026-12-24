package com.tracewayapp.traceway.monitors.store;

import com.tracewayapp.traceway.db.Db;
import com.tracewayapp.traceway.db.Rows;
import com.tracewayapp.traceway.monitors.model.SyntheticCheck;
import jakarta.inject.Inject;
import jakarta.inject.Singleton;
import org.jdbi.v3.core.Handle;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/** Synthetic checks in SQLite or PostgreSQL. */
@Singleton
public final class SqlSyntheticCheckRepository implements SyntheticCheckRepository {
    private static final String TABLE = "synthetic_checks";
    private static final String SELECT = "SELECT c.id, c.project_id, c.name, c.check_type, c.enabled, c.interval_seconds, "
            + "c.timeout_seconds, c.config, c.failure_threshold, c.current_status, c.consecutive_failures, c.last_run_at, "
            + "c.last_state_change_at, c.next_run_at, c.created_at, c.updated_at FROM synthetic_checks c";
    private static final String IN_ORGANIZATION = " JOIN projects p ON p.id = c.project_id WHERE p.organization_id = :organization_id";

    private final Db db;

    @Inject
    SqlSyntheticCheckRepository(Db db) {
        this.db = db;
    }

    @Override
    public int create(Handle tx, SyntheticCheck check) {
        return Rows.insert(tx, TABLE, check);
    }

    @Override
    public void update(Handle tx, SyntheticCheck check) {
        tx.createUpdate("""
                        UPDATE synthetic_checks SET name = :name, enabled = :enabled, interval_seconds = :interval_seconds,
                        timeout_seconds = :timeout_seconds, config = :config, failure_threshold = :failure_threshold,
                        next_run_at = :next_run_at, updated_at = :updated_at WHERE id = :id""")
                .bind("name", check.name())
                .bind("enabled", check.enabled())
                .bind("interval_seconds", check.intervalSeconds())
                .bind("timeout_seconds", check.timeoutSeconds())
                .bind("config", check.config())
                .bind("failure_threshold", check.failureThreshold())
                .bind("next_run_at", check.nextRunAt())
                .bind("updated_at", check.updatedAt())
                .bind("id", check.id())
                .execute();
    }

    @Override
    public void delete(Handle tx, int id, UUID projectId) {
        tx.createUpdate("DELETE FROM synthetic_checks WHERE id = :id AND project_id = :project_id")
                .bind("id", id).bind("project_id", projectId).execute();
    }

    @Override
    public Optional<SyntheticCheck> findById(Handle tx, int id) {
        return findById(tx, id, "");
    }

    @Override
    public Optional<SyntheticCheck> findByIdForUpdate(Handle tx, int id) {
        return findById(tx, id, db.isSqlite() ? "" : " FOR NO KEY UPDATE");
    }

    private static Optional<SyntheticCheck> findById(Handle tx, int id, String lock) {
        return tx.createQuery(SELECT + " WHERE c.id = :id" + lock).bind("id", id).mapTo(SyntheticCheck.class).findFirst();
    }

    @Override
    public Optional<SyntheticCheck> findByIdForProject(Handle tx, int id, UUID projectId) {
        return tx.createQuery(SELECT + " WHERE c.id = :id AND c.project_id = :project_id")
                .bind("id", id).bind("project_id", projectId).mapTo(SyntheticCheck.class).findFirst();
    }

    @Override
    public Optional<SyntheticCheck> findByIdInOrganization(Handle tx, int id, int organizationId) {
        return tx.createQuery(SELECT + IN_ORGANIZATION + " AND c.id = :id")
                .bind("id", id).bind("organization_id", organizationId).mapTo(SyntheticCheck.class).findFirst();
    }

    @Override
    public List<SyntheticCheck> findByProject(Handle tx, UUID projectId) {
        return tx.createQuery(SELECT + " WHERE c.project_id = :project_id ORDER BY c.name ASC, c.id ASC")
                .bind("project_id", projectId).mapTo(SyntheticCheck.class).list();
    }

    @Override
    public List<SyntheticCheck> findByOrganization(Handle tx, int organizationId) {
        return tx.createQuery(SELECT + IN_ORGANIZATION + " ORDER BY c.name ASC, c.id ASC")
                .bind("organization_id", organizationId).mapTo(SyntheticCheck.class).list();
    }

    @Override
    public List<SyntheticCheck> findDueEnabled(Handle tx, Instant now, int limit) {
        return tx.createQuery(SELECT + " WHERE c.enabled = true AND c.next_run_at <= :now ORDER BY c.next_run_at ASC, c.id ASC LIMIT :limit")
                .bind("now", now).bind("limit", limit).mapTo(SyntheticCheck.class).list();
    }

    @Override
    public void setNextRun(Handle tx, int id, Instant nextRunAt) {
        tx.createUpdate("UPDATE synthetic_checks SET next_run_at = :next_run_at WHERE id = :id")
                .bind("next_run_at", nextRunAt).bind("id", id).execute();
    }

    @Override
    public void applyRunState(Handle tx, int id, String status, int consecutiveFailures, Instant lastRunAt, Instant stateChangeAt) {
        String change = stateChangeAt == null ? "" : ", last_state_change_at = :last_state_change_at";
        var update = tx.createUpdate("UPDATE synthetic_checks SET current_status = :current_status, "
                        + "consecutive_failures = :consecutive_failures, last_run_at = :last_run_at" + change + " WHERE id = :id")
                .bind("current_status", status)
                .bind("consecutive_failures", consecutiveFailures)
                .bind("last_run_at", lastRunAt)
                .bind("id", id);
        if (stateChangeAt != null) {
            update.bind("last_state_change_at", stateChangeAt);
        }
        update.execute();
    }

    @Override
    public int countDownByProject(Handle tx, UUID projectId) {
        return tx.createQuery("SELECT COUNT(*) FROM synthetic_checks WHERE project_id = :project_id AND enabled = true AND current_status = 'down'")
                .bind("project_id", projectId).mapTo(Integer.class).one();
    }

    @Override
    public int countDownByOrganization(Handle tx, int organizationId) {
        return tx.createQuery("SELECT COUNT(*) FROM synthetic_checks c" + IN_ORGANIZATION + " AND c.enabled = true AND c.current_status = 'down'")
                .bind("organization_id", organizationId).mapTo(Integer.class).one();
    }

    @Override
    public int countDownAll(Handle tx) {
        return tx.createQuery("SELECT COUNT(*) FROM synthetic_checks WHERE enabled = true AND current_status = 'down'")
                .mapTo(Integer.class).one();
    }
}
