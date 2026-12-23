package com.tracewayapp.traceway.ops.report;

import com.tracewayapp.traceway.clientmetrics.HealthStats;
import com.tracewayapp.traceway.config.Storage;
import com.tracewayapp.traceway.db.Db;
import com.tracewayapp.traceway.ingest.client.ClientMetrics;
import com.tracewayapp.traceway.monitoring.Monitoring;
import com.tracewayapp.traceway.monitors.engine.SyntheticsHealth;
import com.tracewayapp.traceway.ops.Periodic;
import com.tracewayapp.traceway.ops.health.DuckDbStats;
import com.tracewayapp.traceway.outbox.Outbox;
import com.tracewayapp.traceway.telemetry.store.IngestCounters;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/** The gauges the server reports about itself while self-monitoring is on. */
public final class Reporters implements AutoCloseable {
    private static final Duration FAST = Duration.ofSeconds(10);

    private final List<Periodic> running = new ArrayList<>();

    public static Reporters start() {
        Reporters reporters = new Reporters();
        reporters.running.add(Periodic.start("process metrics", Duration.ofSeconds(30), new ProcessReporter()));
        if (Db.storage() == Storage.PGCH) {
            reporters.running.add(Periodic.start("clickhouse metrics", Duration.ofMinutes(1), new ClickHouseReporter(Db.clickhouse())));
        }
        if (Db.duckDb() != null) {
            reporters.running.add(Periodic.start("telemetry database metrics", FAST, duckDb()));
        }
        reporters.running.add(Periodic.start("outbox metrics", FAST, outbox()));
        reporters.running.add(Periodic.start("synthetics metrics", FAST, synthetics()));
        reporters.running.add(Periodic.start("slo metrics", Duration.ofSeconds(30), new SloReporter()));
        reporters.running.add(Periodic.start("client metrics metrics", FAST, clientMetrics()));
        return reporters;
    }

    private static Runnable duckDb() {
        Totals totals = new Totals();
        return () -> {
            DuckDbStats engine = DuckDbStats.read();
            totals.report("traceway.duckdb.rows_dropped.delta",
                    IngestCounters.droppedRows().values().stream().mapToLong(Long::longValue).sum());
            totals.report("traceway.duckdb.insert_failures.delta", IngestCounters.insertFailures());
            totals.report("traceway.duckdb.read_pool.wait_count.delta", engine.readPoolWaitCount());
            totals.report("traceway.duckdb.read_pool.wait_ms.delta", engine.readPoolWaitMs());
            Monitoring.metric("traceway.duckdb.db_size_mb", megabytes(engine.dbSizeBytes()));
            Monitoring.metric("traceway.duckdb.wal_size_mb", megabytes(engine.walSizeBytes()));
            Monitoring.metric("traceway.duckdb.memory_used_mb", megabytes(engine.memoryUsedBytes()));
            Monitoring.metric("traceway.duckdb.read_pool.in_use", engine.readPoolInUse());
        };
    }

    private static Runnable outbox() {
        Totals totals = new Totals();
        return () -> {
            Outbox.HealthStats stats = Outbox.healthSnapshot();
            Monitoring.metric("traceway.outbox.pending", stats.pending());
            Monitoring.metric("traceway.outbox.sending", stats.sending());
            Monitoring.metric("traceway.outbox.oldest_pending_sec", stats.oldestPendingAgeSec());
            Monitoring.metric("traceway.outbox.failed_rows", stats.failedRows());
            totals.report("traceway.outbox.sent.delta", stats.sentTotal());
            totals.report("traceway.outbox.terminal_failures.delta", stats.terminalFailuresTotal());
        };
    }

    private static Runnable synthetics() {
        Totals totals = new Totals();
        return () -> {
            SyntheticsHealth.Stats stats = SyntheticsHealth.get().snapshot();
            Monitoring.metric("traceway.synthetics.queued", stats.queuedRuns());
            Monitoring.metric("traceway.synthetics.claimed", stats.claimedRuns());
            Monitoring.metric("traceway.synthetics.oldest_queued_sec", stats.oldestQueuedAgeSec());
            Monitoring.metric("traceway.synthetics.checks_down", stats.checksDown());
            Monitoring.metric("traceway.synthetics.runners_online", stats.runnersOnline());
            totals.report("traceway.synthetics.executed.delta", stats.executedTotal());
            totals.report("traceway.synthetics.missed.delta", stats.missedTotal());
        };
    }

    /** What arrived, how many cells are held (the cap on them is what bounds memory), the last flush and what was dropped. */
    private static Runnable clientMetrics() {
        HealthStats[] previous = new HealthStats[1];
        return () -> {
            HealthStats now = ClientMetrics.pipeline().snapshot();
            HealthStats before = previous[0];
            previous[0] = now;
            if (before == null) {
                return;
            }
            Monitoring.metric("traceway.client_metrics.requests.delta", Totals.added(before.requests(), now.requests()));
            Monitoring.metric("traceway.client_metrics.observations.delta", Totals.added(before.observations(), now.observations()));
            Monitoring.metric("traceway.client_metrics.folded_dimensions.delta",
                    Totals.added(before.foldedDimensions(), now.foldedDimensions()));
            Monitoring.metric("traceway.client_metrics.cells", now.cells());
            Monitoring.metric("traceway.client_metrics.flush_ms", now.lastFlushMs());
            Monitoring.metric("traceway.client_metrics.flush_rows", now.lastFlushRows());
            now.dropped().forEach((reason, total) -> {
                double added = Totals.added(before.dropped().getOrDefault(reason, 0L), total);
                if (added > 0) {
                    Monitoring.metric("traceway.client_metrics.dropped.delta", added, Map.of("reason", reason));
                }
            });
        };
    }

    static double megabytes(long bytes) {
        return bytes / 1024.0 / 1024.0;
    }

    @Override
    public void close() {
        running.forEach(Periodic::close);
    }
}
