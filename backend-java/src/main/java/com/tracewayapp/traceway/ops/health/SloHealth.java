package com.tracewayapp.traceway.ops.health;

import com.tracewayapp.traceway.db.Repositories;

import java.time.Instant;
import java.util.UUID;

/**
 * The {@code slo} part of {@code GET /api/health/deep}, also reported as {@code traceway.slo.*}. The worker that computes
 * SLOs registers a {@link Source} in its module's {@code init}; without one the part is left out.
 *
 * @param runningForSec how long the pass in progress has run, 0 between passes
 * @param freshness     null when the main database could not answer
 */
public record SloHealth(long computedTotal, long errorsTotal, long timeoutsTotal, Instant lastTickAt, double runningForSec,
        int ownedShards, int instances, Tick lastTick, Freshness freshness) {
    /** One pass over the due SLOs. */
    public record Tick(Instant at, double durationMs, double computeMs, double storeMs, double snapshotMs, int slos, int errors,
            int timeouts, int fullSnapshots, int buckets, Slowest slowest) {}

    public record Slowest(int id, UUID projectId, String kind, double durationMs) {}

    public record Freshness(int enabled, int stale, double maxStalenessSec, int backfillPending) {}

    @FunctionalInterface
    public interface Source {
        SloHealth snapshot();
    }

    /** Null without an SLO worker. */
    public static SloHealth read() {
        return Repositories.has(Source.class) ? Repositories.get(Source.class).snapshot() : null;
    }
}
