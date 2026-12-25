package com.tracewayapp.traceway.services.clientmetrics;

import com.tracewayapp.traceway.config.Log;
import com.tracewayapp.traceway.db.Db;
import com.tracewayapp.traceway.models.clientmetrics.GuardEntry;
import com.tracewayapp.traceway.models.telemetry.HistogramCell;
import com.tracewayapp.traceway.models.telemetry.MetricExemplar;
import com.tracewayapp.traceway.models.telemetry.MetricPoint;
import com.tracewayapp.traceway.repositories.telemetry.MetricHistogramRepository;
import com.tracewayapp.traceway.repositories.telemetry.MetricPointRepository;
import com.tracewayapp.traceway.repositories.transactional.GuardEntryRepository;
import com.tracewayapp.traceway.services.ingest.EnvNumber;
import com.tracewayapp.traceway.services.metrics.MetricRegistrar;
import com.tracewayapp.traceway.services.metrics.MetricRegistration;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;
import org.springframework.stereotype.Service;

/** The client metrics pipeline of this server, on its databases. */
@Service
public class ClientMetrics {
    private static final long ERROR_INTERVAL_NANOS = Duration.ofMinutes(1).toNanos();

    private final MetricRegistrar registrar;
    private final ClientMetricsPipeline pipeline;
    private final CountryLookup countries = CountryLookup.fromEnvironment();
    private final AtomicLong lastError = new AtomicLong(System.nanoTime() - ERROR_INTERVAL_NANOS);

    ClientMetrics(Db db, MetricHistogramRepository histograms, MetricPointRepository points, GuardEntryRepository guardEntries,
            MetricRegistrar registrar, BackendInstances instances) {
        this.registrar = registrar;
        this.pipeline = new ClientMetricsPipeline(new Tables(histograms, points), PipelineConfig.defaults()
                .withLimits(EnvNumber.positive("CLIENT_METRICS_FLUSH_SECONDS", 0),
                        EnvNumber.positive("CLIENT_METRICS_MAX_CELLS", 0), EnvNumber.positive("CLIENT_METRICS_DEDUP_MB", 0))
                .sharing(instances::instances, new SharedGuard(db, guardEntries), histograms::hotSeries)
                .reporting(this::report, this::register));
    }

    public ClientMetricsPipeline pipeline() {
        return pipeline;
    }

    /** The address of a sender for the cap per address, and its country as a dimension. */
    public Client clientOf(Sender sender) {
        return new Client(sender.address(), countries.country(sender.headers(), sender.address()));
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
            db.transaction(() -> {
                entries.insert(added, Instant.now());
                return null;
            });
        }

        @Override
        public List<GuardEntry> load(long day, Instant since) {
            return db.transaction(() -> entries.findSince(day, since));
        }

        @Override
        public void prune(long beforeDay) {
            db.transaction(() -> {
                entries.pruneBefore(beforeDay);
                return null;
            });
        }
    }
}
