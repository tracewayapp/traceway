package com.tracewayapp.traceway.monitoring.report;

import com.tracewayapp.traceway.db.Database;
import com.tracewayapp.traceway.db.Db;
import com.tracewayapp.traceway.db.InstrumentedDataSource;
import com.tracewayapp.traceway.monitoring.IngestMetrics;
import com.tracewayapp.traceway.monitoring.Monitoring;
import com.tracewayapp.traceway.repositories.telemetry.IngestCounters;
import com.tracewayapp.traceway.services.metrics.MetricRegistrar;
import com.tracewayapp.traceway.services.projects.ProjectCache;
import com.tracewayapp.traceway.services.symbolication.UploadedSymbols;
import com.tracewayapp.traceway.services.symbolication.cache.CacheStats;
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
    private final UploadedSymbols uploadedSymbols;
    private final MetricRegistrar metricRegistrar;
    private final ProjectCache projectCache;
    private final Totals totals = new Totals();
    private Duration cpu;
    private long cpuReadAt;

    ProcessReporter(Db db, UploadedSymbols uploadedSymbols, MetricRegistrar metricRegistrar,
            ProjectCache projectCache) {
        this.db = db;
        this.uploadedSymbols = uploadedSymbols;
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
        reportSymbolCache(uploadedSymbols.stats());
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

    private void reportSymbolCache(UploadedSymbols.Stats stats) {
        CacheStats cache = stats.cache();
        Monitoring.metric("traceway.sourcemap.entries", cache.entries());
        Monitoring.metric("traceway.sourcemap.bytes", cache.bytes());
        Monitoring.metric("traceway.sourcemap.negative_entries", cache.negativeEntries());
        Monitoring.metric("traceway.sourcemap.parse_ms", cache.lastLoadMillis());
        Monitoring.metric("traceway.sourcemap.warmup_backlog", stats.warmupBacklog());
        totals.report("traceway.sourcemap.hits.delta", cache.hits());
        totals.report("traceway.sourcemap.misses.delta", cache.misses());
        totals.report("traceway.sourcemap.evictions.delta", cache.evictions());
        totals.report("traceway.sourcemap.load_failures.delta", cache.failures());
        totals.report("traceway.sourcemap.not_found.delta", cache.notFound());
        totals.report("traceway.sourcemap.negative_hits.delta", cache.negativeHits());
        totals.report("traceway.sourcemap.store_hits.delta", stats.storeHits());
        totals.report("traceway.sourcemap.builds.delta", stats.builds());
        totals.report("traceway.sourcemap.warmup_dropped.delta", stats.warmupDropped());
        if (cache.onDisk()) {
            Monitoring.metric("traceway.sourcemap.disk.entries", cache.entries());
            Monitoring.metric("traceway.sourcemap.disk.bytes", cache.bytes());
            totals.report("traceway.sourcemap.disk.hits.delta", cache.hits());
            totals.report("traceway.sourcemap.disk.evictions.delta", cache.evictions());
        }
    }
}
