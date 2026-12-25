package com.tracewayapp.traceway.services.slo;

import com.tracewayapp.traceway.db.Db;
import com.tracewayapp.traceway.models.slo.Slo;
import com.tracewayapp.traceway.repositories.transactional.SloRepository;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

/**
 * How the SLO worker of this instance does, for {@code /api/health/deep}.
 *
 * @param freshness covers every instance, and also shows a worker that stopped; null when the main database did not answer
 */
public record SloHealth(long computedTotal, long errorsTotal, long timeoutsTotal, Instant lastTickAt, double runningForSec,
                        int ownedShards, int instances, Tick lastTick, Freshness freshness) {
    private static final Duration STALE_AFTER = Duration.ofMinutes(5);

    public record Slowest(int id, UUID projectId, String kind, double durationMs) {}

    public record Tick(Instant at, double durationMs, double computeMs, double storeMs, double snapshotMs, int slos, int errors,
                       int timeouts, int fullSnapshots, int buckets, Slowest slowest) {}

    public record Freshness(int enabled, int stale, double maxStalenessSec, int backfillPending) {
        static Freshness read(Db db, SloRepository sloRepository, Instant now) {
            return of(db.transaction(() -> sloRepository.findEnabled()), now);
        }

        static Freshness of(List<Slo> enabled, Instant now) {
            int stale = 0;
            int pending = 0;
            double worst = 0;
            for (Slo slo : enabled) {
                Instant last = slo.computedAt() == null ? slo.createdAt() : slo.computedAt();
                Duration age = Duration.between(last, now);
                worst = Math.max(worst, age.toNanos() / 1e9);
                if (slo.computedAt() == null || age.compareTo(STALE_AFTER) > 0) {
                    stale++;
                }
                if (isBackfillPending(slo)) {
                    pending++;
                }
            }
            return new Freshness(enabled.size(), stale, worst, pending);
        }

        private static boolean isBackfillPending(Slo slo) {
            return slo.gapFrom() != null || slo.historyFrom() == null || slo.lastBucketAt() == null
                    || slo.historyFrom().isAfter(slo.lastBucketAt().minus(slo.window()));
        }
    }
}
