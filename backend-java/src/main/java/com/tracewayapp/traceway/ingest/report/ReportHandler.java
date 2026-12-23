package com.tracewayapp.traceway.ingest.report;

import com.tracewayapp.traceway.auth.AuthContext;
import com.tracewayapp.traceway.http.Ctx;
import com.tracewayapp.traceway.http.Handler;
import com.tracewayapp.traceway.http.binding.Binder;
import com.tracewayapp.traceway.ingest.ClientLogLimiter;
import com.tracewayapp.traceway.ingest.Healthchecks;
import com.tracewayapp.traceway.ingest.IngestBody;
import com.tracewayapp.traceway.ingest.IngestMetrics;
import com.tracewayapp.traceway.ingest.IngestPermission;
import com.tracewayapp.traceway.ingest.ReportEvent;
import com.tracewayapp.traceway.ingest.ReportHooks;
import com.tracewayapp.traceway.ingest.recordings.RecordingUploader;
import com.tracewayapp.traceway.ingest.registry.MetricRegistrar;
import com.tracewayapp.traceway.json.GoJson;
import com.tracewayapp.traceway.middleware.Bodies;
import com.tracewayapp.traceway.monitoring.Monitoring;
import com.tracewayapp.traceway.monitoring.TracedSpan;
import com.tracewayapp.traceway.projects.Project;
import com.tracewayapp.traceway.telemetry.model.MetricPoint;
import com.tracewayapp.traceway.telemetry.store.EndpointRepository;
import com.tracewayapp.traceway.telemetry.store.ExceptionRepository;
import com.tracewayapp.traceway.telemetry.store.MetricPointRepository;
import com.tracewayapp.traceway.telemetry.store.SessionRepository;
import com.tracewayapp.traceway.telemetry.store.SpanRepository;
import com.tracewayapp.traceway.telemetry.store.TaskRepository;

import java.io.IOException;
import java.time.Instant;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

/** {@code POST /api/report}: the deprecated native protocol, which browser and mobile SDKs before 2.0 still speak. */
public final class ReportHandler implements Handler {
    private static final ReportRequest EMPTY = new ReportRequest(null, null, null, null);

    @Override
    public void handle(Ctx c) throws Exception {
        Project project = AuthContext.project(c);
        byte[] body;
        ReportRequest request;
        try (TracedSpan _ = Monitoring.startSpan("report.parse_body")) {
            try (TracedSpan _ = Monitoring.startSpan("report.read_body")) {
                body = IngestBody.of(c).readAll();
            }
            try (TracedSpan span = Monitoring.startSpan("report.decode_json")) {
                span.set("report.body_bytes", body.length);
                request = Binder.decode(body, ReportRequest.class);
            }
        } catch (IOException | Binder.BindException e) {
            if (!IngestBody.discardOversized(c, e)) {
                Bodies.rejectIngestBindError(c, e, e.getMessage());
            }
            return;
        }
        request = request == null ? EMPTY : request;
        String problem = request.problem();
        if (problem != null) {
            c.json(400, GoJson.error(problem));
            return;
        }
        MessageThrottle.Result admitted =
                MessageThrottle.apply(ClientLogLimiter.shared(), project, c.clientIP(), request, Instant.now());
        if (admitted.dropped() > 0) {
            c.header("X-Traceway-Dropped-Logs", Integer.toString(admitted.dropped()));
        }

        long started = System.nanoTime();
        ConvertedReport converted;
        try (TracedSpan _ = Monitoring.startSpan("report.convert_frames")) {
            converted = ReportConverter.convert(project, c.clientIP(), admitted.request());
        }
        if (admitted.review() != null) {
            converted.exceptions().add(admitted.review());
        }
        // Counted before the plan takes the recordings out, which are not telemetry either way.
        int recordingBytes = converted.recordingBytes();
        IngestPermission permission = IngestPermission.of(project);
        IngestMetrics.reportPlan(project, permission);
        ConvertedReport rows = withoutHealthchecks(project, converted).permitted(permission);
        long convertedAt = System.nanoTime();

        store(project, rows);
        int messages = (int) rows.exceptions().stream().filter(row -> row.isMessage() && row != admitted.review()).count();
        IngestMetrics.get().logsAccepted(messages);
        IngestMetrics.get().stored(new IngestMetrics.Batch(IngestMetrics.Signal.NATIVE, "report", (convertedAt - started) / 1e6,
                (System.nanoTime() - convertedAt) / 1e6, rows.telemetryRows(), body.length));
        if (project.organizationId() != null) {
            broadcast(project, permission, rows, Math.max(0, body.length - recordingBytes), recordingBytes);
        }
        RecordingUploader.enqueue(rows.recordings());
        c.json(200, Map.of());
    }

    private static ConvertedReport withoutHealthchecks(Project project, ConvertedReport rows) {
        Healthchecks.Filtered filtered = Healthchecks.filter(project, rows.endpoints(), rows.exceptions());
        if (filtered.dropped().isEmpty()) {
            return rows;
        }
        IngestMetrics.get().healthchecksDropped(IngestMetrics.Signal.NATIVE, filtered.dropped().size());
        return rows.withRequests(Healthchecks.dropSubtrees(rows.spans(), filtered.dropped(), Set.of()), filtered.endpoints());
    }

    /** A failure answers 500, on which the SDKs send the batch again. */
    private static void store(Project project, ConvertedReport rows) {
        traced("report.insert.spans", () -> SpanRepository.get().insertNative(rows.spans()));
        if (!rows.endpoints().isEmpty()) {
            traced("report.insert.endpoints", () -> EndpointRepository.get().insert(rows.endpoints()));
        }
        if (!rows.tasks().isEmpty()) {
            traced("report.insert.tasks", () -> TaskRepository.get().insert(rows.tasks()));
        }
        if (!rows.sessions().isEmpty()) {
            traced("report.upsert.sessions", () -> SessionRepository.get().upsert(rows.sessions()));
        }
        traced("report.insert.exceptions", () -> ExceptionRepository.get().insert(rows.exceptions()));
        if (!rows.points().isEmpty()) {
            traced("report.insert.metric_points", () -> MetricPointRepository.get().insert(rows.points()));
            MetricRegistrar.registerNames(project.id(), rows.points().stream().map(MetricPoint::name).collect(Collectors.toSet()));
        }
    }

    private static void traced(String span, Runnable insert) {
        try (TracedSpan _ = Monitoring.startSpan(span)) {
            insert.run();
        }
    }

    private static void broadcast(Project project, IngestPermission permission, ConvertedReport rows, int telemetryBytes,
            int recordingBytes) {
        ReportEvent event = ReportEvent.of(project.organizationId(), project.id()).withExceptions(rows.exceptions());
        if (permission.data()) {
            event = event.withData(rows.endpoints().size(), rows.tasks().size(), telemetryBytes);
        }
        if (permission.replay()) {
            event = event.withRecordings(rows.recordings().size(), recordingBytes);
        }
        ReportHooks.broadcast(event);
    }
}
