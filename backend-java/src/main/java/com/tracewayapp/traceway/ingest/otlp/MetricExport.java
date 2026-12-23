package com.tracewayapp.traceway.ingest.otlp;

import com.google.protobuf.Message;
import com.tracewayapp.traceway.auth.AuthContext;
import com.tracewayapp.traceway.clientmetrics.ClientMetricsPipeline;
import com.tracewayapp.traceway.clientmetrics.IngestResult;
import com.tracewayapp.traceway.http.Ctx;
import com.tracewayapp.traceway.http.Handler;
import com.tracewayapp.traceway.ingest.ClientSide;
import com.tracewayapp.traceway.ingest.IngestMetrics;
import com.tracewayapp.traceway.ingest.IngestMiddleware;
import com.tracewayapp.traceway.ingest.IngestPermission;
import com.tracewayapp.traceway.ingest.ReportEvent;
import com.tracewayapp.traceway.ingest.ReportHooks;
import com.tracewayapp.traceway.ingest.client.ClientMetrics;
import com.tracewayapp.traceway.ingest.registry.MetricRegistrar;
import com.tracewayapp.traceway.projects.Project;
import com.tracewayapp.traceway.telemetry.store.MetricPointRepository;
import io.opentelemetry.proto.collector.metrics.v1.ExportMetricsServiceRequest;
import io.opentelemetry.proto.collector.metrics.v1.ExportMetricsServiceResponse;

import java.io.IOException;
import java.time.Instant;

/** {@code POST /api/otel/v1/metrics}. */
public final class MetricExport implements Handler {
    private static final Message ACCEPTED = ExportMetricsServiceResponse.getDefaultInstance();

    @Override
    public void handle(Ctx c) throws Exception {
        Project project = AuthContext.project(c);
        boolean fromClient = ClientSide.is(project);
        OtlpHttp.Decoded<ExportMetricsServiceRequest> export;
        try {
            export = OtlpHttp.decode(c, fromClient ? ClientMetricsPipeline.MAX_BODY_BYTES : IngestMiddleware.MAX_OTLP_BYTES,
                    ExportMetricsServiceRequest.getDefaultInstance(), false);
        } catch (IOException e) {
            OtlpHttp.reject(c, e);
            return;
        }
        if (!IngestPermission.of(project).data()) {
            IngestMetrics.get().planLimited(project.organizationId());
        } else {
            if (fromClient) {
                aggregate(c, project, export);
            } else if (!store(c, project, export)) {
                return;
            }
            if (project.organizationId() != null) {
                ReportHooks.broadcast(ReportEvent.of(project.organizationId(), project.id()).withData(0, 0, export.bytes()));
            }
        }
        OtlpHttp.respond(c, ACCEPTED);
    }

    /**
     * Merges the samples of a browser or app into the cells in memory. Nothing is written here, so the cost of a request does
     * not depend on storage and storage does not see one write per client.
     */
    private static void aggregate(Ctx c, Project project, OtlpHttp.Decoded<ExportMetricsServiceRequest> export) {
        Storing timer = new Storing();
        IngestResult result = ClientMetrics.pipeline().ingest(project.id(), export.request(), ClientMetrics.clientOf(c), Instant.now());
        IngestMetrics.get().stored(new IngestMetrics.Batch(IngestMetrics.Signal.METRICS, "metric_histograms", timer.lapMillis(), 0, result.accepted(),
                export.bytes()));
    }

    /** False when the points could not be stored; the answer is then written. */
    private static boolean store(Ctx c, Project project, OtlpHttp.Decoded<ExportMetricsServiceRequest> export) {
        Storing timer = new Storing();
        ConvertedMetrics converted = MetricConverter.convert(project.id(), export.request());
        double convertMillis = timer.lapMillis();
        try {
            MetricPointRepository.get().insert(converted.points());
        } catch (RuntimeException e) {
            Storing.abort(c, "metric points", e);
            return false;
        }
        double insertMillis = timer.lapMillis();
        // After the write that can answer 503: the exporter sends the request again, and histograms added to memory by the
        // failed attempt would be counted twice.
        Instant now = Instant.now();
        for (ConvertedMetrics.SeriesSample sample : converted.histograms()) {
            ClientMetrics.pipeline().addSeries(project.id(), sample.name(), sample.at(), sample.tags(), sample.histogram(),
                    sample.cumulative(), now);
        }
        if (!converted.points().isEmpty() || !converted.histograms().isEmpty()) {
            MetricRegistrar.register(project.id(), converted.registrations());
        }
        IngestMetrics.get().stored(new IngestMetrics.Batch(IngestMetrics.Signal.METRICS, "metric_points", convertMillis, insertMillis,
                converted.points().size(), export.bytes()));
        return true;
    }
}
