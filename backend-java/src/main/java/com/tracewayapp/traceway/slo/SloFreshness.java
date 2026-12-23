package com.tracewayapp.traceway.slo;

import com.tracewayapp.traceway.db.Db;
import com.tracewayapp.traceway.ops.health.SloHealth.Freshness;
import java.time.Duration;
import java.time.Instant;
import java.util.List;

/** How old the snapshots of every instance's objectives are, which also shows a worker that stopped. */
final class SloFreshness {
    private static final Duration STALE_AFTER = Duration.ofMinutes(5);

    private SloFreshness() {}

    static Freshness read(Instant now) {
        List<Slo> enabled = Db.transaction(tx -> SloRepository.get().findEnabled(tx));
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
