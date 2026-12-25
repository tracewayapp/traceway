package com.tracewayapp.traceway.monitoring.report;

import com.tracewayapp.traceway.monitoring.Monitoring;
import com.tracewayapp.traceway.services.slo.SloHealth;
import com.tracewayapp.traceway.services.slo.SloWorker;
import java.time.Instant;
import java.util.Map;

/** {@code traceway.slo.*}. */
final class SloReporter implements Runnable {
    private final SloWorker sloWorker;
    private final Totals totals = new Totals();
    private Instant reportedTick;

    SloReporter(SloWorker sloWorker) {
        this.sloWorker = sloWorker;
    }

    @Override
    public void run() {
        SloHealth stats = sloWorker.health();
        if (stats.freshness() != null) {
            Monitoring.metric("traceway.slo.enabled", stats.freshness().enabled());
            Monitoring.metric("traceway.slo.stale", stats.freshness().stale());
            Monitoring.metric("traceway.slo.max_staleness_sec", stats.freshness().maxStalenessSec());
            Monitoring.metric("traceway.slo.backfill_pending", stats.freshness().backfillPending());
        }
        Monitoring.metric("traceway.slo.tick.running_sec", stats.runningForSec());
        Monitoring.metric("traceway.slo.shards_owned", stats.ownedShards());
        Monitoring.metric("traceway.slo.instances", stats.instances());
        SloHealth.Tick tick = stats.lastTick();
        if (tick != null && !tick.at().equals(reportedTick)) {
            reportTick(tick);
            reportedTick = tick.at();
        }
        totals.report("traceway.slo.computed.delta", stats.computedTotal());
        totals.report("traceway.slo.errors.delta", stats.errorsTotal());
        totals.report("traceway.slo.timeouts.delta", stats.timeoutsTotal());
    }

    private static void reportTick(SloHealth.Tick tick) {
        Monitoring.metric("traceway.slo.tick.duration_ms", tick.durationMs());
        Monitoring.metric("traceway.slo.tick.compute_ms", tick.computeMs());
        Monitoring.metric("traceway.slo.tick.store_ms", tick.storeMs());
        Monitoring.metric("traceway.slo.tick.snapshot_ms", tick.snapshotMs());
        Monitoring.metric("traceway.slo.tick.slos", tick.slos());
        Monitoring.metric("traceway.slo.tick.buckets", tick.buckets());
        Monitoring.metric("traceway.slo.tick.full_snapshots", tick.fullSnapshots());
        if (tick.slowest() != null) {
            Monitoring.metric("traceway.slo.tick.slowest_ms", tick.slowest().durationMs(), Map.of("kind", tick.slowest().kind()));
        }
    }
}
