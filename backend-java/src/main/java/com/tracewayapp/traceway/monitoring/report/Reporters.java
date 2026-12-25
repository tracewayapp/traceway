package com.tracewayapp.traceway.monitoring.report;

import com.tracewayapp.traceway.config.Storage;
import com.tracewayapp.traceway.db.Db;
import com.tracewayapp.traceway.lifecycle.BackgroundWork;
import com.tracewayapp.traceway.models.health.DuckDbStats;
import com.tracewayapp.traceway.monitoring.Monitoring;
import com.tracewayapp.traceway.repositories.telemetry.IngestCounters;
import com.tracewayapp.traceway.repositories.telemetry.StorageHealthRepository;
import com.tracewayapp.traceway.services.clientmetrics.ClientMetrics;
import com.tracewayapp.traceway.services.clientmetrics.HealthStats;
import com.tracewayapp.traceway.services.metrics.MetricRegistrar;
import com.tracewayapp.traceway.services.ops.Periodic;
import com.tracewayapp.traceway.services.outbox.Outbox;
import com.tracewayapp.traceway.services.projects.ProjectCache;
import com.tracewayapp.traceway.services.slo.SloWorker;
import com.tracewayapp.traceway.services.symbolication.UploadedSymbols;
import com.tracewayapp.traceway.services.synthetics.SyntheticsHealth;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.springframework.stereotype.Component;

/** The gauges the server reports about itself while self-monitoring is on. */
@Component
public class Reporters extends BackgroundWork {
    private static final Duration FAST = Duration.ofSeconds(10);

    private final Db db;
    private final UploadedSymbols uploadedSymbols;
    private final MetricRegistrar metricRegistrar;
    private final SyntheticsHealth syntheticsHealth;
    private final ClientMetrics clientMetrics;
    private final ProjectCache projectCache;
    private final SloWorker sloWorker;
    private final Outbox outbox;
    private final StorageHealthRepository storageHealthRepository;
    private final List<Periodic> running = new ArrayList<>();

    Reporters(Db db, UploadedSymbols uploadedSymbols, MetricRegistrar metricRegistrar,
            SyntheticsHealth syntheticsHealth, ClientMetrics clientMetrics, ProjectCache projectCache, SloWorker sloWorker,
            Outbox outbox, StorageHealthRepository storageHealthRepository) {
        this.db = db;
        this.uploadedSymbols = uploadedSymbols;
        this.metricRegistrar = metricRegistrar;
        this.syntheticsHealth = syntheticsHealth;
        this.clientMetrics = clientMetrics;
        this.projectCache = projectCache;
        this.sloWorker = sloWorker;
        this.outbox = outbox;
        this.storageHealthRepository = storageHealthRepository;
    }

    @Override
    protected void begin() {
        if (!Monitoring.enabled()) {
            return;
        }
        running.add(Periodic.start("process metrics", Duration.ofSeconds(30), new ProcessReporter(db, uploadedSymbols,
                metricRegistrar, projectCache)));
        if (db.storage() == Storage.PGCH) {
            running.add(Periodic.start("clickhouse metrics", Duration.ofMinutes(1), new ClickHouseReporter(db.clickhouse())));
        }
        if (db.duckDb() != null) {
            running.add(Periodic.start("telemetry database metrics", FAST, duckDb()));
        }
        running.add(Periodic.start("outbox metrics", FAST, outbox()));
        running.add(Periodic.start("synthetics metrics", FAST, synthetics()));
        running.add(Periodic.start("slo metrics", Duration.ofSeconds(30), new SloReporter(sloWorker)));
        running.add(Periodic.start("client metrics metrics", FAST, clientMetrics()));
    }

    private Runnable duckDb() {
        Totals totals = new Totals();
        return () -> {
            DuckDbStats engine = storageHealthRepository.duckDb();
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

    private Runnable outbox() {
        Totals totals = new Totals();
        return () -> {
            Outbox.HealthStats stats = outbox.healthSnapshot();
            Monitoring.metric("traceway.outbox.pending", stats.pending());
            Monitoring.metric("traceway.outbox.sending", stats.sending());
            Monitoring.metric("traceway.outbox.oldest_pending_sec", stats.oldestPendingAgeSec());
            Monitoring.metric("traceway.outbox.failed_rows", stats.failedRows());
            totals.report("traceway.outbox.sent.delta", stats.sentTotal());
            totals.report("traceway.outbox.terminal_failures.delta", stats.terminalFailuresTotal());
        };
    }

    private Runnable synthetics() {
        Totals totals = new Totals();
        return () -> {
            SyntheticsHealth.Stats stats = syntheticsHealth.snapshot();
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
    private Runnable clientMetrics() {
        HealthStats[] previous = new HealthStats[1];
        return () -> {
            HealthStats now = clientMetrics.pipeline().snapshot();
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
    protected void end() {
        running.forEach(Periodic::close);
    }
}
