package com.tracewayapp.traceway.ops.report;

import com.tracewayapp.traceway.db.Database;
import com.tracewayapp.traceway.db.Db;
import com.tracewayapp.traceway.db.InstrumentedDataSource;
import com.tracewayapp.traceway.ingest.registry.MetricRegistrar;
import com.tracewayapp.traceway.monitoring.IngestMetrics;
import com.tracewayapp.traceway.monitoring.Monitoring;
import com.tracewayapp.traceway.ops.health.SymbolCacheStats;
import com.tracewayapp.traceway.projects.ProjectCache;
import com.tracewayapp.traceway.telemetry.store.IngestCounters;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Map;
import java.util.Optional;
import java.util.stream.Stream;

/** The process itself: ingest pressure, memory, CPU, connection pools and caches. */
final class ProcessReporter implements Runnable {
    private final Db db;
    private final SymbolCacheStats.Source symbolCacheStatsSource;
    private final MetricRegistrar metricRegistrar;
    private final ProjectCache projectCache;
    private final Totals totals = new Totals();
    private Duration cpu;
    private long cpuReadAt;

    ProcessReporter(Db db, SymbolCacheStats.Source symbolCacheStatsSource, MetricRegistrar metricRegistrar,
            ProjectCache projectCache) {
        this.db = db;
        this.symbolCacheStatsSource = symbolCacheStatsSource;
        this.metricRegistrar = metricRegistrar;
        this.projectCache = projectCache;
    }

    @Override
    public void run() {
        IngestMetrics.reportVolume();
        totals.report("traceway.ingest.admission_rejected.delta", IngestCounters.ingestRejections());
        totals.report("traceway.storage.rows_dropped.delta",
                IngestCounters.droppedRows().values().stream().mapToLong(Long::longValue).sum());
        Monitoring.metric("traceway.ingest.in_flight", IngestMetrics.inFlight());
        reportMemory();
        reportCpu();
        reportPool("main", db.main());
        reportPool("telemetry", db.telemetry());
        reportSymbolCache(symbolCacheStatsSource.snapshot());
        Monitoring.metric("traceway.cache.projects.entries", projectCache.entries());
        Monitoring.metric("traceway.cache.metric_registry.entries", metricRegistrar.knownCount());
    }

    private static void reportMemory() {
        try (Stream<String> lines = Files.lines(Path.of("/proc/self/status"))) {
            lines.filter(line -> line.startsWith("VmRSS:")).findFirst().ifPresent(line ->
                    Monitoring.metric("traceway.proc.rss_mb", Long.parseLong(line.replaceAll("[^0-9]", "")) / 1024.0));
        } catch (IOException e) {
            // Only Linux has the file.
        }
    }

    /** The share of the processors a container is allowed, not of the host's. */
    private void reportCpu() {
        Optional<Duration> used = ProcessHandle.current().info().totalCpuDuration();
        if (used.isEmpty()) {
            return;
        }
        long now = System.nanoTime();
        if (cpu != null && used.get().compareTo(cpu) >= 0) {
            double share = (double) used.get().minus(cpu).toNanos() / (now - cpuReadAt) / Runtime.getRuntime().availableProcessors();
            Monitoring.metric("traceway.proc.cpu_pcnt", share * 100);
        }
        cpu = used.get();
        cpuReadAt = now;
    }

    private void reportPool(String pool, Database database) {
        if (database == null || !(database.dataSource() instanceof InstrumentedDataSource connections)) {
            return;
        }
        InstrumentedDataSource.PoolStats stats = connections.stats();
        Map<String, String> tags = Map.of("pool", pool);
        Monitoring.metric("traceway.db.pool.open", stats.open(), tags);
        Monitoring.metric("traceway.db.pool.in_use", stats.inUse(), tags);
        Monitoring.metric("traceway.db.pool.idle", stats.idle(), tags);
        Monitoring.metric("traceway.db.pool.max_open", stats.maxOpen(), tags);
        totals.report("traceway.db.pool.wait_count.delta", stats.waits(), tags);
        totals.report("traceway.db.pool.wait_ms.delta", stats.waitedNanos() / 1e6, tags);
    }

    private void reportSymbolCache(SymbolCacheStats stats) {
        Monitoring.metric("traceway.sourcemap.entries", stats.entries());
        Monitoring.metric("traceway.sourcemap.bytes", stats.bytes());
        Monitoring.metric("traceway.sourcemap.negative_entries", stats.negativeEntries());
        Monitoring.metric("traceway.sourcemap.parse_ms", stats.lastParseMs());
        Monitoring.metric("traceway.sourcemap.warmup_backlog", stats.warmupBacklog());
        totals.report("traceway.sourcemap.hits.delta", stats.hits());
        totals.report("traceway.sourcemap.misses.delta", stats.misses());
        totals.report("traceway.sourcemap.evictions.delta", stats.evictions());
        totals.report("traceway.sourcemap.load_failures.delta", stats.failures());
        totals.report("traceway.sourcemap.not_found.delta", stats.notFound());
        totals.report("traceway.sourcemap.negative_hits.delta", stats.negativeHits());
        totals.report("traceway.sourcemap.store_hits.delta", stats.storeHits());
        totals.report("traceway.sourcemap.builds.delta", stats.builds());
        totals.report("traceway.sourcemap.warmup_dropped.delta", stats.warmupDropped());
        if (stats.onDisk()) {
            Monitoring.metric("traceway.sourcemap.disk.entries", stats.entries());
            Monitoring.metric("traceway.sourcemap.disk.bytes", stats.bytes());
            totals.report("traceway.sourcemap.disk.hits.delta", stats.hits());
            totals.report("traceway.sourcemap.disk.evictions.delta", stats.evictions());
        }
    }
}
