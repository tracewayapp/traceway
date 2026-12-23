package com.tracewayapp.traceway.monitors.store;

import com.tracewayapp.traceway.db.Repositories;
import com.tracewayapp.traceway.monitors.model.CheckRun;
import org.jdbi.v3.core.Handle;

import java.time.Duration;
import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.Optional;

/**
 * The run queue, {@code check_runs}. Every transition is guarded by the state it starts from and reports whether it won,
 * so any number of instances can work on one queue.
 */
public interface CheckRunRepository {
    static CheckRunRepository get() {
        return Repositories.get(CheckRunRepository.class);
    }

    /** Queued and claimed rows. */
    record Counts(int queuedCount, int claimedCount) {}

    int enqueue(Handle tx, CheckRun run);

    Optional<CheckRun> findById(Handle tx, int id);

    /** Queued, unexpired runs of the given types, oldest first. */
    List<CheckRun> findClaimable(Handle tx, Collection<String> types, Instant now, int limit);

    /** queued to claimed. False when another claimer won, the run expired or its check is paused: do not execute it. */
    boolean claim(Handle tx, int id, String claimedBy, Instant now);

    void delete(Handle tx, int id);

    /**
     * Finishes a run while the caller still owns the claim. False means it was handed to someone else, and the caller
     * must drop its outcome.
     */
    boolean deleteClaimedBy(Handle tx, int id, String claimedBy);

    /** Drops the check's queued runs and keeps its claimed ones from being picked up again. */
    void pauseCheck(Handle tx, int checkId);

    /**
     * Makes a claimed run impossible to hand over, before a probe that may have side effects is sent. False when the
     * claim is gone, and then the probe must not be sent.
     */
    boolean closePickupWindow(Handle tx, int id, String owner);

    /** Requeues runs whose claimer died; {@code expires_at} still bounds how late they may run. */
    void reclaimStaleClaimed(Handle tx, Instant cutoff);

    /**
     * Requeues what an owner still holds. The row keeps the owner's name, so a probe that finishes late can still store
     * its result until somebody else claims the run.
     *
     * @param limit how long the statement may take
     */
    void releaseClaimedBy(Handle tx, String claimedBy, Instant now, Duration limit);

    boolean deleteExpiredQueued(Handle tx, int id, Instant now);

    /** Queued runs nobody picked up in time. */
    List<CheckRun> findExpiredQueued(Handle tx, Instant now, int limit);

    boolean hasPendingForCheck(Handle tx, int checkId);

    Counts countsForHealth(Handle tx);

    Optional<CheckRun> oldestQueued(Handle tx);
}
