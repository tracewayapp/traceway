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
import jakarta.inject.Inject;
import jakarta.inject.Singleton;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.IntSupplier;

/** The client metrics pipeline of this server, on its databases. */
@Singleton
public final class ClientMetrics {
    private static final long ERROR_INTERVAL_NANOS = Duration.ofMinutes(1).toNanos();

    private final MetricRegistrar registrar;
    private final ClientMetricsPipeline pipeline;
    private final CountryLookup countries = CountryLookup.fromEnvironment();
    private final AtomicLong lastError = new AtomicLong(System.nanoTime() - ERROR_INTERVAL_NANOS);
    private volatile IntSupplier instances = () -> 1;

    @Inject
    ClientMetrics(Db db, MetricHistogramRepository histograms, MetricPointRepository points, GuardEntryRepository guardEntries,
            MetricRegistrar registrar) {
        this.registrar = registrar;
        this.pipeline = new ClientMetricsPipeline(new Tables(histograms, points), PipelineConfig.defaults()
                .withLimits(EnvNumber.positive("CLIENT_METRICS_FLUSH_SECONDS", 0), EnvNumber.positive("CLIENT_METRICS_MAX_CELLS", 0),
                        EnvNumber.positive("CLIENT_METRICS_DEDUP_MB", 0))
                .sharing(() -> instances.getAsInt(), new SharedGuard(db, guardEntries), histograms::hotSeries)
                .reporting(this::report, this::register));
    }

    public ClientMetricsPipeline pipeline() {
        return pipeline;
    }

    /** Who sent a request: its address for the per-address cap, and its country as a dimension. */
    public Client clientOf(Ctx c) {
        String ip = c.clientIP();
        return new Client(ip, countries.country(c::header, ip));
    }

    /** Says how many backend instances share the traffic, so the caps per address and project are divided among them. */
    public void countInstancesWith(IntSupplier count) {
        instances = count;
    }

    private void report(Exception error) {
        long now = System.nanoTime();
        long last = lastError.get();
        if (now - last >= ERROR_INTERVAL_NANOS && lastError.compareAndSet(last, now)) {
            Log.error("client metrics flush failed", error);
        }
    }

    private void register(UUID projectId, List<SeenMetric> metrics) {
        registrar.registerNow(projectId, metrics.stream().map(metric -> new MetricRegistration(metric.name(),
                metric.unit(), metric.histogram() ? MetricRegistration.HISTOGRAM : MetricRegistration.COUNTER)).toList());
    }

    private record Tables(MetricHistogramRepository histograms, MetricPointRepository points) implements MetricSink {
        @Override
        public void writeHistograms(List<HistogramCell> cells) {
            histograms.insertCells(cells);
        }

        @Override
        public void writePoints(List<MetricPoint> rows) {
            points.insert(rows);
        }

        @Override
        public void writeExemplars(List<MetricExemplar> exemplars) {
            histograms.insertExemplars(exemplars);
        }
    }

    private record SharedGuard(Db db, GuardEntryRepository entries) implements GuardStore {
        @Override
        public void save(List<GuardEntry> added) {
            db.transaction(tx -> {
                entries.insert(tx, added, Instant.now());
                return null;
            });
        }

        @Override
        public List<GuardEntry> load(long day, Instant since) {
            return db.transaction(tx -> entries.findSince(tx, day, since));
        }

        @Override
        public void prune(long beforeDay) {
            db.transaction(tx -> {
                entries.pruneBefore(tx, beforeDay);
                return null;
            });
        }
    }
}
