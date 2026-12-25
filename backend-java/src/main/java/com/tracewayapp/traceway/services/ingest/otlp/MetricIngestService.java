package com.tracewayapp.traceway.services.ingest.otlp;

import com.tracewayapp.traceway.models.projects.Project;
import com.tracewayapp.traceway.repositories.telemetry.MetricPointRepository;
import com.tracewayapp.traceway.services.clientmetrics.ClientMetrics;
import com.tracewayapp.traceway.services.clientmetrics.IngestResult;
import com.tracewayapp.traceway.services.clientmetrics.Sender;
import com.tracewayapp.traceway.services.ingest.ClientSide;
import com.tracewayapp.traceway.services.ingest.IngestMetrics;
import com.tracewayapp.traceway.services.ingest.IngestPermissions;
import com.tracewayapp.traceway.services.ingest.ReportEvent;
import com.tracewayapp.traceway.services.ingest.ReportListeners;
import com.tracewayapp.traceway.services.ingest.Stopwatch;
import com.tracewayapp.traceway.services.metrics.MetricRegistrar;
import io.opentelemetry.proto.collector.metrics.v1.ExportMetricsServiceRequest;
import io.opentelemetry.proto.collector.metrics.v1.ExportMetricsServiceResponse;
import java.time.Instant;
import org.springframework.stereotype.Service;

/** Takes in the metrics of OpenTelemetry SDKs and collectors, and those of browsers and apps. */
@Service
public class MetricIngestService {
    private final IngestPermissions ingestPermissions;
    private final IngestMetrics ingestMetrics;
    private final ReportListeners reportListeners;
    private final ClientMetrics clientMetrics;
    private final MetricPointRepository metricPointRepository;
    private final MetricRegistrar metricRegistrar;

    MetricIngestService(IngestPermissions ingestPermissions, IngestMetrics ingestMetrics, ReportListeners reportListeners,
            ClientMetrics clientMetrics, MetricPointRepository metricPointRepository, MetricRegistrar metricRegistrar) {
        this.ingestPermissions = ingestPermissions;
        this.ingestMetrics = ingestMetrics;
        this.reportListeners = reportListeners;
        this.clientMetrics = clientMetrics;
        this.metricPointRepository = metricPointRepository;
        this.metricRegistrar = metricRegistrar;
    }

    /** @param bytes the size of the upload */
    public ExportMetricsServiceResponse store(Project project, Sender sender, ExportMetricsServiceRequest export, int bytes) {
        if (ingestPermissions.of(project).data()) {
            if (ClientSide.is(project)) {
                aggregate(project, sender, export, bytes);
            } else {
                store(project, export, bytes);
            }
            if (project.organizationId() != null) {
                reportListeners.stored(ReportEvent.of(project.organizationId(), project.id()).withData(0, 0, bytes));
            }
        } else {
            ingestMetrics.planLimited(project.organizationId());
        }
        return ExportMetricsServiceResponse.getDefaultInstance();
    }

    /**
     * Merges the samples of a browser or app into the cells in memory. Nothing is written here, so the cost of a request does
     * not depend on storage and storage does not see one write per client.
     */
    private void aggregate(Project project, Sender sender, ExportMetricsServiceRequest export, int bytes) {
        Stopwatch stopwatch = new Stopwatch();
        IngestResult result =
                clientMetrics.pipeline().ingest(project.id(), export, clientMetrics.clientOf(sender), Instant.now());
        ingestMetrics.stored(new IngestMetrics.Batch(IngestMetrics.Signal.METRICS, "metric_histograms", stopwatch.lapMillis(), 0,
                result.accepted(), bytes));
    }

    private void store(Project project, ExportMetricsServiceRequest export, int bytes) {
        Stopwatch stopwatch = new Stopwatch();
        ConvertedMetrics converted = MetricConverter.convert(project.id(), export);
        double convertMillis = stopwatch.lapMillis();
        StoreFailures.storing("metric points", () -> metricPointRepository.insert(converted.points()));
        double insertMillis = stopwatch.lapMillis();
        // After the write that can answer 503: the exporter sends the request again, and histograms added to memory by the
        // failed attempt would be counted twice.
        Instant now = Instant.now();
        for (ConvertedMetrics.SeriesSample sample : converted.histograms()) {
            clientMetrics.pipeline().addSeries(project.id(), sample.name(), sample.at(), sample.tags(), sample.histogram(),
                    sample.cumulative(), now);
        }
        if (!converted.points().isEmpty() || !converted.histograms().isEmpty()) {
            metricRegistrar.register(project.id(), converted.registrations());
        }
        ingestMetrics.stored(new IngestMetrics.Batch(IngestMetrics.Signal.METRICS, "metric_points", convertMillis, insertMillis,
                converted.points().size(), bytes));
    }
}
