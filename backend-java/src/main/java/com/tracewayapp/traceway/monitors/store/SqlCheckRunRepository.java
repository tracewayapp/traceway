package com.tracewayapp.traceway.monitors.store;

import com.tracewayapp.traceway.db.Db;
import com.tracewayapp.traceway.db.Rows;
import com.tracewayapp.traceway.monitors.model.CheckRun;
import jakarta.inject.Inject;
import jakarta.inject.Singleton;
import org.jdbi.v3.core.Handle;

import java.time.Duration;
import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.Optional;

/** The run queue in SQLite or PostgreSQL. */
@Singleton
public final class SqlCheckRunRepository implements CheckRunRepository {
    private static final String SELECT = "SELECT id, check_id, project_id, check_type, status, scheduled_for, expires_at, "
            + "claimed_at, claimed_by, created_at FROM check_runs";

    private final Db db;

    @Inject
    SqlCheckRunRepository(Db db) {
        this.db = db;
    }

    @Override
    public int enqueue(Handle tx, CheckRun run) {
        return Rows.insert(tx, "check_runs", run);
    }

    @Override
    public Optional<CheckRun> findById(Handle tx, int id) {
        return tx.createQuery(SELECT + " WHERE id = :id").bind("id", id).mapTo(CheckRun.class).findFirst();
    }

    @Override
    public List<CheckRun> findClaimable(Handle tx, Collection<String> types, Instant now, int limit) {
        return tx.createQuery(SELECT + " WHERE status = 'queued' AND expires_at > :now AND check_type IN (<types>) "
                        + "ORDER BY scheduled_for ASC, id ASC LIMIT :limit")
                .bindList("types", List.copyOf(types)).bind("now", now).bind("limit", limit)
                .mapTo(CheckRun.class).list();
    }

    @Override
    public boolean claim(Handle tx, int id, String claimedBy, Instant now) {
        // Pausing and finishing also lock the check before the run. A busy check is skipped, so a batch cannot deadlock.
        String lock = db.isSqlite() ? "" : " FOR SHARE SKIP LOCKED";
        return tx.createUpdate("UPDATE check_runs SET status = 'claimed', claimed_at = :now, claimed_by = :claimed_by "
                        + "WHERE id = :id AND status = 'queued' AND expires_at > :now "
                        + "AND EXISTS (SELECT 1 FROM synthetic_checks WHERE id = check_runs.check_id AND enabled" + lock + ")")
                .bind("now", now).bind("claimed_by", claimedBy).bind("id", id).execute() > 0;
    }

    @Override
    public void delete(Handle tx, int id) {
        tx.createUpdate("DELETE FROM check_runs WHERE id = :id").bind("id", id).execute();
    }

    @Override
    public boolean deleteClaimedBy(Handle tx, int id, String claimedBy) {
        return tx.createUpdate("DELETE FROM check_runs WHERE id = :id AND status IN ('claimed', 'queued') "
                        + "AND claimed_by <> '' AND claimed_by = :claimed_by")
                .bind("id", id).bind("claimed_by", claimedBy).execute() > 0;
    }

    @Override
    public void pauseCheck(Handle tx, int checkId) {
        // Untouched rows first: under READ COMMITTED a claim that wins against this delete is visible to the update.
        tx.createUpdate("DELETE FROM check_runs WHERE check_id = :check_id AND status = 'queued' AND claimed_by = ''")
                .bind("check_id", checkId).execute();
        tx.createUpdate("UPDATE check_runs SET expires_at = created_at, status = 'claimed', "
                        + "claimed_at = COALESCE(claimed_at, :paused_at) WHERE check_id = :check_id AND claimed_by <> ''")
                .bind("check_id", checkId).bind("paused_at", Instant.now()).execute();
    }

    @Override
    public boolean closePickupWindow(Handle tx, int id, String owner) {
        return tx.createUpdate("UPDATE check_runs SET expires_at = created_at "
                        + "WHERE id = :id AND status = 'claimed' AND claimed_by = :owner AND expires_at > created_at")
                .bind("id", id).bind("owner", owner).execute() > 0;
    }

    @Override
    public void reclaimStaleClaimed(Handle tx, Instant cutoff) {
        tx.createUpdate("UPDATE check_runs SET status = 'queued', claimed_at = NULL, claimed_by = '' "
                + "WHERE status = 'claimed' AND claimed_at < :cutoff").bind("cutoff", cutoff).execute();
    }

    @Override
    public void releaseClaimedBy(Handle tx, String claimedBy, Instant now, Duration limit) {
        tx.createUpdate("""
                        UPDATE check_runs SET status = 'queued', claimed_at = NULL
                        WHERE status = 'claimed' AND claimed_by = :claimed_by AND expires_at > :now AND expires_at > created_at
                        AND EXISTS (SELECT 1 FROM synthetic_checks WHERE id = check_runs.check_id AND enabled)""")
                .bind("claimed_by", claimedBy).bind("now", now)
                .setQueryTimeout((int) Math.max(1, limit.toSeconds())).execute();
    }

    @Override
    public boolean deleteExpiredQueued(Handle tx, int id, Instant now) {
        return tx.createUpdate("DELETE FROM check_runs WHERE id = :id AND status = 'queued' AND expires_at <= :now")
                .bind("id", id).bind("now", now).execute() > 0;
    }

    @Override
    public List<CheckRun> findExpiredQueued(Handle tx, Instant now, int limit) {
        return tx.createQuery(SELECT + " WHERE status = 'queued' AND expires_at <= :now ORDER BY expires_at ASC, id ASC LIMIT :limit")
                .bind("now", now).bind("limit", limit).mapTo(CheckRun.class).list();
    }

    @Override
    public boolean hasPendingForCheck(Handle tx, int checkId) {
        return tx.createQuery("SELECT COUNT(*) FROM check_runs WHERE check_id = :check_id AND status IN ('queued', 'claimed')")
                .bind("check_id", checkId).mapTo(Integer.class).one() > 0;
    }

    @Override
    public Counts countsForHealth(Handle tx) {
        return tx.createQuery("SELECT COALESCE(SUM(CASE WHEN status = 'queued' THEN 1 ELSE 0 END), 0) AS queued_count, "
                        + "COALESCE(SUM(CASE WHEN status = 'claimed' THEN 1 ELSE 0 END), 0) AS claimed_count FROM check_runs")
                .mapTo(Counts.class).one();
    }

    @Override
    public Optional<CheckRun> oldestQueued(Handle tx) {
        return tx.createQuery(SELECT + " WHERE status = 'queued' ORDER BY scheduled_for ASC, id ASC LIMIT 1")
                .mapTo(CheckRun.class).findFirst();
    }
}
