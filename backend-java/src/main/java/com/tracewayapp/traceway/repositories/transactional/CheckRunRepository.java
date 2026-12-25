package com.tracewayapp.traceway.repositories.transactional;

import com.tracewayapp.traceway.db.Db;
import com.tracewayapp.traceway.db.Rows;
import com.tracewayapp.traceway.models.synthetics.CheckRun;
import java.time.Duration;
import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/** The run queue in SQLite or PostgreSQL. */
@Repository
public class CheckRunRepository {
    /** Queued and claimed rows. */
    public record Counts(int queuedCount, int claimedCount) {}

    private static final String SELECT = "SELECT id, check_id, project_id, check_type, status, scheduled_for, expires_at, "
            + "claimed_at, claimed_by, created_at FROM check_runs";

    private final JdbcClient jdbc;
    private final Db db;

    CheckRunRepository(JdbcClient jdbc, Db db) {
        this.jdbc = jdbc;
        this.db = db;
    }

    public int enqueue(CheckRun run) {
        return Rows.insert(jdbc, "check_runs", run);
    }

    public Optional<CheckRun> findById(int id) {
        return jdbc.sql(SELECT + " WHERE id = :id").param("id", id).query(CheckRun.class).optional();
    }

    /** Queued, unexpired runs of the given types, oldest first. */
    public List<CheckRun> findClaimable(Collection<String> types, Instant now, int limit) {
        return jdbc.sql(SELECT + " WHERE status = 'queued' AND expires_at > :now AND check_type IN (:types) "
                        + "ORDER BY scheduled_for ASC, id ASC LIMIT :limit")
                .param("types", List.copyOf(types)).param("now", now).param("limit", limit)
                .query(CheckRun.class).list();
    }

    /** queued to claimed. False when another claimer won, the run expired or its check is paused: do not execute it. */
    public boolean claim(int id, String claimedBy, Instant now) {
        // Pausing and finishing also lock the check before the run. A busy check is skipped, so a batch cannot deadlock.
        String lock = db.isSqlite() ? "" : " FOR SHARE SKIP LOCKED";
        return jdbc.sql("UPDATE check_runs SET status = 'claimed', claimed_at = :now, claimed_by = :claimed_by "
                        + "WHERE id = :id AND status = 'queued' AND expires_at > :now "
                        + "AND EXISTS (SELECT 1 FROM synthetic_checks WHERE id = check_runs.check_id AND enabled" + lock + ")")
                .param("now", now).param("claimed_by", claimedBy).param("id", id).update() > 0;
    }

    /**
     * Finishes a run while the caller still owns the claim. False means it was handed to someone else, and the caller
     * must drop its outcome.
     */
    public boolean deleteClaimedBy(int id, String claimedBy) {
        return jdbc.sql("DELETE FROM check_runs WHERE id = :id AND status IN ('claimed', 'queued') "
                        + "AND claimed_by <> '' AND claimed_by = :claimed_by")
                .param("id", id).param("claimed_by", claimedBy).update() > 0;
    }

    /** Drops the check's queued runs and keeps its claimed ones from being picked up again. */
    public void pauseCheck(int checkId) {
        // Untouched rows first: under READ COMMITTED a claim that wins against this delete is visible to the update.
        jdbc.sql("DELETE FROM check_runs WHERE check_id = :check_id AND status = 'queued' AND claimed_by = ''")
                .param("check_id", checkId).update();
        jdbc.sql("UPDATE check_runs SET expires_at = created_at, status = 'claimed', "
                        + "claimed_at = COALESCE(claimed_at, :paused_at) WHERE check_id = :check_id AND claimed_by <> ''")
                .param("check_id", checkId).param("paused_at", Instant.now()).update();
    }

    /**
     * Makes a claimed run impossible to hand over, before a probe that may have side effects is sent. False when the
     * claim is gone, and then the probe must not be sent.
     */
    public boolean closePickupWindow(int id, String owner) {
        return jdbc.sql("UPDATE check_runs SET expires_at = created_at "
                        + "WHERE id = :id AND status = 'claimed' AND claimed_by = :owner AND expires_at > created_at")
                .param("id", id).param("owner", owner).update() > 0;
    }

    /** Requeues runs whose claimer died; {@code expires_at} still bounds how late they may run. */
    public void reclaimStaleClaimed(Instant cutoff) {
        jdbc.sql("UPDATE check_runs SET status = 'queued', claimed_at = NULL, claimed_by = '' "
                + "WHERE status = 'claimed' AND claimed_at < :cutoff").param("cutoff", cutoff).update();
    }

    /**
     * Requeues what an owner still holds. The row keeps the owner's name, so a probe that finishes late can still store
     * its result until somebody else claims the run.
     *
     * @param limit how long the statement may take
     */
    public void releaseClaimedBy(String claimedBy, Instant now, Duration limit) {
        jdbc.sql("""
                        UPDATE check_runs SET status = 'queued', claimed_at = NULL
                        WHERE status = 'claimed' AND claimed_by = :claimed_by AND expires_at > :now AND expires_at > created_at
                        AND EXISTS (SELECT 1 FROM synthetic_checks WHERE id = check_runs.check_id AND enabled)""")
                .param("claimed_by", claimedBy).param("now", now)
                .withQueryTimeout((int) Math.max(1, limit.toSeconds())).update();
    }

    public boolean deleteExpiredQueued(int id, Instant now) {
        return jdbc.sql("DELETE FROM check_runs WHERE id = :id AND status = 'queued' AND expires_at <= :now")
                .param("id", id).param("now", now).update() > 0;
    }

    /** Queued runs nobody picked up in time. */
    public List<CheckRun> findExpiredQueued(Instant now, int limit) {
        return jdbc.sql(SELECT + " WHERE status = 'queued' AND expires_at <= :now ORDER BY expires_at ASC, id ASC LIMIT :limit")
                .param("now", now).param("limit", limit).query(CheckRun.class).list();
    }

    public boolean hasPendingForCheck(int checkId) {
        return jdbc.sql("SELECT COUNT(*) FROM check_runs WHERE check_id = :check_id AND status IN ('queued', 'claimed')")
                .param("check_id", checkId).query(Integer.class).single() > 0;
    }

    public Counts countsForHealth() {
        return jdbc.sql("SELECT COALESCE(SUM(CASE WHEN status = 'queued' THEN 1 ELSE 0 END), 0) AS queued_count, "
                        + "COALESCE(SUM(CASE WHEN status = 'claimed' THEN 1 ELSE 0 END), 0) AS claimed_count FROM check_runs")
                .query(Counts.class).single();
    }

    public Optional<CheckRun> oldestQueued() {
        return jdbc.sql(SELECT + " WHERE status = 'queued' ORDER BY scheduled_for ASC, id ASC LIMIT 1")
                .query(CheckRun.class).optional();
    }
}
