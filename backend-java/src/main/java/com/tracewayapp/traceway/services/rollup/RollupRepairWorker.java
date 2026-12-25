package com.tracewayapp.traceway.services.rollup;

import com.tracewayapp.traceway.config.ClickHouseStorage;
import com.tracewayapp.traceway.config.Config;
import com.tracewayapp.traceway.config.Log;
import com.tracewayapp.traceway.db.Db;
import com.tracewayapp.traceway.lifecycle.BackgroundWork;
import com.tracewayapp.traceway.monitoring.Monitoring;
import com.tracewayapp.traceway.repositories.telemetry.clickhouse.ClickHouseSql;
import com.tracewayapp.traceway.services.ops.Periodic;
import java.time.Duration;
import java.util.concurrent.CancellationException;
import org.jspecify.annotations.Nullable;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;

/**
 * Repairs the metric rollups when an operator asks for it, and ends for good after the first pass that leaves nothing behind. It
 * is opt in because it rewrites parts of the rollup tables, which competes with ingest.
 */
@Service
@ClickHouseStorage
public class RollupRepairWorker extends BackgroundWork {
    private static final Duration PAUSE = Duration.ofHours(1);
    private static final long LOCK = 824737009;

    private final Db db;
    private final ClickHouseSql clickHouseSql;
    private final Config config;
    private Periodic repair;

    RollupRepairWorker(Db db, ClickHouseSql clickHouseSql, Config config) {
        this.db = db;
        this.config = config;
        this.clickHouseSql = clickHouseSql;
    }

    @Override
    protected void begin() {
        if (config.workers().repairRollups()) {
            repair = Periodic.startSpaced("metric rollup repair", PAUSE,
                    worker -> Monitoring.runTask("retention.metric_rollup_repair", () -> run(worker)));
        }
    }

    @Override
    protected void end() {
        if (repair != null) {
            repair.close();
        }
    }

    private void run(Periodic worker) {
        if (db.isSqlite()) {
            repair(worker, null);
            return;
        }
        try {
            db.main().onOneConnection(session -> repairLocked(worker, session.jdbc()));
        } catch (RuntimeException e) {
            Log.warn("metric rollup repair: could not take the lock, retrying in 1h0m0s: %s", e.getMessage());
            Monitoring.captureOnSpan("metric rollup repair: taking the lock", e);
        }
    }

    private void repairLocked(Periodic worker, JdbcClient session) {
        if (!session.sql("SELECT pg_try_advisory_lock(" + LOCK + ")").query(Boolean.class).single()) {
            Log.info("metric rollup repair: another instance is running it, checking again in 1h0m0s");
            Monitoring.skipTask();
            return;
        }
        try {
            repair(worker, session);
        } finally {
            unlock(session);
        }
    }

    private void repair(Periodic worker, JdbcClient session) {
        try {
            RollupRepair.Report report = new RollupRepair(clickHouseSql, new HeldLock(worker, session)).run();
            if (report.skipped().isEmpty()) {
                Log.info("metric rollup repair: complete, METRIC_ROLLUP_REPAIR can be unset");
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

    private static void unlock(JdbcClient session) {
        try {
            session.sql("SELECT pg_advisory_unlock(" + LOCK + ")").query().listOfRows();
        } catch (RuntimeException e) {
            // The connection is gone, and the lock with it.
        }
    }

    /**
     * The lock lives as long as the connection it was taken on, which is held for the whole pass.
     *
     * @param session null on SQLite, which only one server uses
     */
    private record HeldLock(Periodic worker, @Nullable JdbcClient session) implements RollupRepair.Guard {
        @Override
        public void before(String step) {
            pause(Duration.ZERO);
            if (session != null) {
                try {
                    session.sql("SELECT 1").query().listOfRows();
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
