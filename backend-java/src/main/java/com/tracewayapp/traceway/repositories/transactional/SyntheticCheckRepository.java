package com.tracewayapp.traceway.repositories.transactional;

import com.tracewayapp.traceway.db.Db;
import com.tracewayapp.traceway.db.Rows;
import com.tracewayapp.traceway.models.synthetics.SyntheticCheck;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/** Synthetic checks in SQLite or PostgreSQL. */
@Repository
public class SyntheticCheckRepository {
    private static final String TABLE = "synthetic_checks";
    private static final String SELECT = "SELECT c.id, c.project_id, c.name, c.check_type, c.enabled, c.interval_seconds, "
            + "c.timeout_seconds, c.config, c.failure_threshold, c.current_status, c.consecutive_failures, c.last_run_at, "
            + "c.last_state_change_at, c.next_run_at, c.created_at, c.updated_at FROM synthetic_checks c";
    private static final String IN_ORGANIZATION =
            " JOIN projects p ON p.id = c.project_id WHERE p.organization_id = :organization_id";

    private final JdbcClient jdbc;
    private final Db db;

    SyntheticCheckRepository(JdbcClient jdbc, Db db) {
        this.jdbc = jdbc;
        this.db = db;
    }

    public int create(SyntheticCheck check) {
        return Rows.insert(jdbc, TABLE, check);
    }

    /**
     * Writes only what a user edits. The run state belongs to {@link #applyRunState}: a whole-row write could undo a run
     * finishing at the same time on PostgreSQL.
     */
    public void update(SyntheticCheck check) {
        jdbc.sql("""
                        UPDATE synthetic_checks SET name = :name, enabled = :enabled, interval_seconds = :interval_seconds,
                        timeout_seconds = :timeout_seconds, config = :config, failure_threshold = :failure_threshold,
                        next_run_at = :next_run_at, updated_at = :updated_at WHERE id = :id""")
                .param("name", check.name())
                .param("enabled", check.enabled())
                .param("interval_seconds", check.intervalSeconds())
                .param("timeout_seconds", check.timeoutSeconds())
                .param("config", check.config())
                .param("failure_threshold", check.failureThreshold())
                .param("next_run_at", check.nextRunAt())
                .param("updated_at", check.updatedAt())
                .param("id", check.id())
                .update();
    }

    public void delete(int id, UUID projectId) {
        jdbc.sql("DELETE FROM synthetic_checks WHERE id = :id AND project_id = :project_id")
                .param("id", id).param("project_id", projectId).update();
    }

    public Optional<SyntheticCheck> findById(int id) {
        return findById(id, "");
    }

    /**
     * Locks the row on PostgreSQL until the transaction ends, so two results of one check cannot both decide a
     * transition from the same state. Runs and incidents that reference the check can still be inserted meanwhile.
     */
    public Optional<SyntheticCheck> findByIdForUpdate(int id) {
        return findById(id, db.isSqlite() ? "" : " FOR NO KEY UPDATE");
    }

    private Optional<SyntheticCheck> findById(int id, String lock) {
        return jdbc.sql(SELECT + " WHERE c.id = :id" + lock).param("id", id).query(SyntheticCheck.class).optional();
    }

    public Optional<SyntheticCheck> findByIdForProject(int id, UUID projectId) {
        return jdbc.sql(SELECT + " WHERE c.id = :id AND c.project_id = :project_id")
                .param("id", id).param("project_id", projectId).query(SyntheticCheck.class).optional();
    }

    public Optional<SyntheticCheck> findByIdInOrganization(int id, int organizationId) {
        return jdbc.sql(SELECT + IN_ORGANIZATION + " AND c.id = :id")
                .param("id", id).param("organization_id", organizationId).query(SyntheticCheck.class).optional();
    }

    public List<SyntheticCheck> findByProject(UUID projectId) {
        return jdbc.sql(SELECT + " WHERE c.project_id = :project_id ORDER BY c.name ASC, c.id ASC")
                .param("project_id", projectId).query(SyntheticCheck.class).list();
    }

    public List<SyntheticCheck> findByOrganization(int organizationId) {
        return jdbc.sql(SELECT + IN_ORGANIZATION + " ORDER BY c.name ASC, c.id ASC")
                .param("organization_id", organizationId).query(SyntheticCheck.class).list();
    }

    /** Enabled checks whose next run is due, longest due first. */
    public List<SyntheticCheck> findDueEnabled(Instant now, int limit) {
        return jdbc.sql(SELECT
                        + " WHERE c.enabled = true AND c.next_run_at <= :now ORDER BY c.next_run_at ASC, c.id ASC LIMIT :limit")
                .param("now", now).param("limit", limit).query(SyntheticCheck.class).list();
    }

    public void setNextRun(int id, Instant nextRunAt) {
        jdbc.sql("UPDATE synthetic_checks SET next_run_at = :next_run_at WHERE id = :id")
                .param("next_run_at", nextRunAt).param("id", id).update();
    }

    /** Stores the outcome of a run; {@code stateChangeAt} is null when the status did not change. */
    public void applyRunState(int id, String status, int consecutiveFailures, Instant lastRunAt, Instant stateChangeAt) {
        String change = stateChangeAt == null ? "" : ", last_state_change_at = :last_state_change_at";
        var update = jdbc.sql("UPDATE synthetic_checks SET current_status = :current_status, "
                        + "consecutive_failures = :consecutive_failures, last_run_at = :last_run_at" + change + " WHERE id = :id")
                .param("current_status", status)
                .param("consecutive_failures", consecutiveFailures)
                .param("last_run_at", lastRunAt)
                .param("id", id);
        if (stateChangeAt != null) {
            update.param("last_state_change_at", stateChangeAt);
        }
        update.update();
    }

    public int countDownByProject(UUID projectId) {
        return jdbc.sql("SELECT COUNT(*) FROM synthetic_checks WHERE project_id = :project_id AND enabled = true "
                        + "AND current_status = 'down'")
                .param("project_id", projectId).query(Integer.class).single();
    }

    public int countDownByOrganization(int organizationId) {
        return jdbc.sql("SELECT COUNT(*) FROM synthetic_checks c" + IN_ORGANIZATION
                        + " AND c.enabled = true AND c.current_status = 'down'")
                .param("organization_id", organizationId).query(Integer.class).single();
    }

    public int countDownAll() {
        return jdbc.sql("SELECT COUNT(*) FROM synthetic_checks WHERE enabled = true AND current_status = 'down'")
                .query(Integer.class).single();
    }
}
