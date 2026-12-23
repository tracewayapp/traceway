package com.tracewayapp.traceway.ingest.client;

import com.tracewayapp.traceway.clientmetrics.Client;
import com.tracewayapp.traceway.clientmetrics.ClientMetricsPipeline;
import com.tracewayapp.traceway.clientmetrics.GuardEntry;
import com.tracewayapp.traceway.clientmetrics.GuardStore;
import com.tracewayapp.traceway.clientmetrics.MetricSink;
import com.tracewayapp.traceway.clientmetrics.PipelineConfig;
import com.tracewayapp.traceway.clientmetrics.SeenMetric;
import com.tracewayapp.traceway.config.Log;
import com.tracewayapp.traceway.db.Db;
import com.tracewayapp.traceway.http.Ctx;
import com.tracewayapp.traceway.ingest.EnvNumber;
import com.tracewayapp.traceway.ingest.registry.MetricRegistrar;
import com.tracewayapp.traceway.ingest.registry.MetricRegistration;
import com.tracewayapp.traceway.telemetry.model.HistogramCell;
import com.tracewayapp.traceway.telemetry.model.MetricExemplar;
import com.tracewayapp.traceway.telemetry.model.MetricPoint;
import com.tracewayapp.traceway.telemetry.store.MetricHistogramRepository;
import com.tracewayapp.traceway.telemetry.store.MetricPointRepository;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.IntSupplier;

/** The client metrics pipeline of this process, on the server's databases. */
public final class ClientMetrics {
    private static final long ERROR_INTERVAL_NANOS = Duration.ofMinutes(1).toNanos();

    private static volatile IntSupplier instances = () -> 1;
    private static final AtomicLong LAST_ERROR = new AtomicLong(System.nanoTime() - ERROR_INTERVAL_NANOS);

    /** Built on first use: the repositories and the environment file are read after classes load. */
    private static final class Shared {
        static final ClientMetricsPipeline PIPELINE = new ClientMetricsPipeline(new Tables(), PipelineConfig.defaults()
                .withLimits(EnvNumber.positive("CLIENT_METRICS_FLUSH_SECONDS", 0), EnvNumber.positive("CLIENT_METRICS_MAX_CELLS", 0),
                        EnvNumber.positive("CLIENT_METRICS_DEDUP_MB", 0))
                .sharing(() -> instances.getAsInt(), new SharedGuard(), MetricHistogramRepository.get()::hotSeries)
                .reporting(ClientMetrics::report, ClientMetrics::register));
        static final CountryLookup COUNTRIES = CountryLookup.fromEnvironment();
    }

    private ClientMetrics() {}

    public static ClientMetricsPipeline pipeline() {
        return Shared.PIPELINE;
    }

    /** Who sent a request: its address for the per-address cap, and its country as a dimension. */
    public static Client clientOf(Ctx c) {
        String ip = c.clientIP();
        return new Client(ip, Shared.COUNTRIES.country(c::header, ip));
    }

    /** Registers how many backend instances share the traffic, so the caps per address and project are divided among them. */
    public static void countInstancesWith(IntSupplier count) {
        instances = count;
    }

    private static void report(Exception error) {
        long now = System.nanoTime();
        long last = LAST_ERROR.get();
        if (now - last >= ERROR_INTERVAL_NANOS && LAST_ERROR.compareAndSet(last, now)) {
            Log.error("client metrics flush failed", error);
        }
    }

    private static void register(UUID projectId, List<SeenMetric> metrics) {
        MetricRegistrar.registerNow(projectId, metrics.stream().map(metric -> new MetricRegistration(metric.name(),
                metric.unit(), metric.histogram() ? MetricRegistration.HISTOGRAM : MetricRegistration.COUNTER)).toList());
    }

    private static final class Tables implements MetricSink {
        @Override
        public void writeHistograms(List<HistogramCell> cells) {
            MetricHistogramRepository.get().insertCells(cells);
        }

        @Override
        public void writePoints(List<MetricPoint> points) {
            MetricPointRepository.get().insert(points);
        }

        @Override
        public void writeExemplars(List<MetricExemplar> exemplars) {
            MetricHistogramRepository.get().insertExemplars(exemplars);
        }
    }

    private static final class SharedGuard implements GuardStore {
        @Override
        public void save(List<GuardEntry> entries) {
            Db.transaction(tx -> {
                GuardEntryRepository.get().insert(tx, entries, Instant.now());
                return null;
            });
        }

        @Override
        public List<GuardEntry> load(long day, Instant since) {
            return Db.transaction(tx -> GuardEntryRepository.get().findSince(tx, day, since));
        }

        @Override
        public void prune(long beforeDay) {
            Db.transaction(tx -> {
                GuardEntryRepository.get().pruneBefore(tx, beforeDay);
                return null;
            });
        }
    }
}
