package com.tracewayapp.traceway.ops.rollup;

import com.tracewayapp.traceway.config.Config;
import com.tracewayapp.traceway.config.Log;
import com.tracewayapp.traceway.db.Db;
import com.tracewayapp.traceway.monitoring.Monitoring;
import com.tracewayapp.traceway.ops.Periodic;
import com.tracewayapp.traceway.telemetry.read.ClickHouseSql;
import com.tracewayapp.traceway.util.GoStrings;
import jakarta.inject.Inject;
import jakarta.inject.Singleton;
import org.jdbi.v3.core.Handle;

import java.time.Duration;
import java.util.concurrent.CancellationException;

/**
 * Repairs the metric rollups when an operator asks for it, and ends for good after the first pass that leaves nothing behind. It
 * is opt in because it rewrites parts of the rollup tables, which competes with ingest.
 */
@Singleton
public final class RollupRepairWorker {
    private static final Duration PAUSE = Duration.ofHours(1);
    private static final long LOCK = 824737009;

    private final Db db;
    private final ClickHouseSql clickHouseSql;

    @Inject
    RollupRepairWorker(Db db, ClickHouseSql clickHouseSql) {
        this.db = db;
        this.clickHouseSql = clickHouseSql;
    }

    /** @return null when the repair is off */
    public Periodic start(Config cfg) {
        if (!GoStrings.parseBool(cfg.metricRollupRepair.trim())) {
            return null;
        }
        if (db.clickhouse() == null) {
            Log.logf("metric rollup repair: METRIC_ROLLUP_REPAIR only applies to ClickHouse telemetry, nothing to do");
            return null;
        }
        return Periodic.startSpaced("metric rollup repair", PAUSE,
                worker -> Monitoring.runTask("retention.metric_rollup_repair", () -> run(worker)));
    }

    private void run(Periodic worker) {
        try (Handle session = db.isSqlite() ? null : db.main().open()) {
            if (session != null && !session.createQuery("SELECT pg_try_advisory_lock(" + LOCK + ")").mapTo(Boolean.class).one()) {
                Log.logf("metric rollup repair: another instance is running it, checking again in 1h0m0s");
                Monitoring.skipTask();
                return;
            }
            try {
                repair(worker, session);
            } finally {
                unlock(session);
            }
        } catch (RuntimeException e) {
            Log.warn("metric rollup repair: could not take the lock, retrying in 1h0m0s: %s", e.getMessage());
            Monitoring.captureOnSpan("metric rollup repair: taking the lock", e);
        }
    }

    private void repair(Periodic worker, Handle session) {
        try {
            RollupRepair.Report report = new RollupRepair(clickHouseSql, new HeldLock(worker, session)).run();
            if (report.skipped().isEmpty()) {
                Log.logf("metric rollup repair: complete, METRIC_ROLLUP_REPAIR can be unset");
                worker.close();
            } else {
                Log.warn("metric rollup repair: %d partitions were skipped, retrying in 1h0m0s: %s", report.skipped().size(),
                        String.join("; ", report.skipped()));
            }
        } catch (CancellationException e) {
            // The server is stopping; the next pass continues where this one stopped.
        } catch (RuntimeException e) {
            Log.warn("metric rollup repair: stopped, retrying in 1h0m0s: %s", e.getMessage());
            Monitoring.captureOnSpan("metric rollup repair stopped", e);
        }
    }

    private static void unlock(Handle session) {
        if (session != null) {
            try {
                session.execute("SELECT pg_advisory_unlock(" + LOCK + ")");
            } catch (RuntimeException e) {
                // The connection is gone, and the lock with it.
            }
        }
    }

    /** The lock lives as long as the connection it was taken on, which is held for the whole pass. */
    private record HeldLock(Periodic worker, Handle session) implements RollupRepair.Guard {
        @Override
        public void before(String step) {
            pause(Duration.ZERO);
            if (session != null) {
                try {
                    session.execute("SELECT 1");
                } catch (RuntimeException e) {
                    throw new IllegalStateException("lost the repair lock before " + step + ": " + e.getMessage(), e);
                }
            }
        }

        @Override
        public void pause(Duration time) {
            RollupRepair.Guard.super.pause(time);
            if (worker.stopping()) {
                throw new CancellationException("the server is stopping");
            }
        }
    }
}
