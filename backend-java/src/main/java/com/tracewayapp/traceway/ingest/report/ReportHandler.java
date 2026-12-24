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
import com.tracewayapp.traceway.ingest.IngestPermissions;
import com.tracewayapp.traceway.ingest.ReportEvent;
import com.tracewayapp.traceway.ingest.ReportHooks;
import com.tracewayapp.traceway.ingest.SourceMapped;
import com.tracewayapp.traceway.ingest.recordings.RecordingUploader;
import com.tracewayapp.traceway.ingest.registry.MetricRegistrar;
import com.tracewayapp.traceway.json.GoJson;
import com.tracewayapp.traceway.middleware.Bodies;
import com.tracewayapp.traceway.monitoring.Monitoring;
import com.tracewayapp.traceway.monitoring.TracedSpan;
import com.tracewayapp.traceway.projects.Project;
import com.tracewayapp.traceway.symbolication.Symbolicator;
import com.tracewayapp.traceway.telemetry.model.MetricPoint;
import com.tracewayapp.traceway.telemetry.store.EndpointRepository;
import com.tracewayapp.traceway.telemetry.store.ExceptionRepository;
import com.tracewayapp.traceway.telemetry.store.MetricPointRepository;
import com.tracewayapp.traceway.telemetry.store.SessionRepository;
import com.tracewayapp.traceway.telemetry.store.SpanRepository;
import com.tracewayapp.traceway.telemetry.store.TaskRepository;
import io.opentelemetry.context.Context;
import jakarta.inject.Inject;
import jakarta.inject.Singleton;
import java.io.IOException;
import java.time.Instant;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

/** {@code POST /api/report}: the deprecated native protocol, which browser and mobile SDKs before 2.0 still speak. */
@Singleton
public final class ReportHandler implements Handler {
    private final MessageThrottle messageThrottle;
    private final IngestPermissions ingestPermissions;
    private final IngestMetrics ingestMetrics;
    private final RecordingUploader recordingUploader;
    private final SpanRepository spanRepository;
    private final EndpointRepository endpointRepository;
    private final TaskRepository taskRepository;
    private final SessionRepository sessionRepository;
    private final ExceptionRepository exceptionRepository;
    private final MetricPointRepository metricPointRepository;
    private final ReportHooks reportHooks;
    private final SourceMapped sourceMapped;
    private final Symbolicator symbolicator;
    private final MetricRegistrar metricRegistrar;

    @Inject
    ReportHandler(MessageThrottle messageThrottle, IngestPermissions ingestPermissions, IngestMetrics ingestMetrics,
            RecordingUploader recordingUploader, SpanRepository spanRepository, EndpointRepository endpointRepository,
            TaskRepository taskRepository, SessionRepository sessionRepository, ExceptionRepository exceptionRepository,
            MetricPointRepository metricPointRepository, ReportHooks reportHooks, SourceMapped sourceMapped,
            Symbolicator symbolicator, MetricRegistrar metricRegistrar) {
        this.messageThrottle = messageThrottle;
        this.ingestPermissions = ingestPermissions;
        this.ingestMetrics = ingestMetrics;
        this.recordingUploader = recordingUploader;
        this.spanRepository = spanRepository;
        this.endpointRepository = endpointRepository;
        this.taskRepository = taskRepository;
        this.sessionRepository = sessionRepository;
        this.exceptionRepository = exceptionRepository;
        this.metricPointRepository = metricPointRepository;
        this.reportHooks = reportHooks;
        this.sourceMapped = sourceMapped;
        this.symbolicator = symbolicator;
        this.metricRegistrar = metricRegistrar;
    }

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
        String problem = request.problem();
        if (problem != null) {
            c.json(400, GoJson.error(problem));
            return;
        }
        MessageThrottle.Result admitted =
                messageThrottle.apply(ClientLogLimiter.shared(), project, c.clientIP(), request, Instant.now());
        if (admitted.dropped() > 0) {
            c.header("X-Traceway-Dropped-Logs", Integer.toString(admitted.dropped()));
        }

        long started = System.nanoTime();
        ConvertedReport converted;
        Context parent = Context.current();
        try (TracedSpan _ = Monitoring.startSpan("report.convert_frames")) {
            converted = ReportConverter.convert(sourceMapped, symbolicator, project, c.clientIP(), admitted.request(), parent);
        }
        if (admitted.review() != null) {
            converted.exceptions().add(admitted.review());
        }
        // Counted before the plan takes the recordings out, which are not telemetry either way.
        int recordingBytes = converted.recordingBytes();
        IngestPermission permission = ingestPermissions.of(project);
        ingestMetrics.reportPlan(project, permission);
        ConvertedReport rows = withoutHealthchecks(project, converted).permitted(permission);
        long convertedAt = System.nanoTime();

        store(project, rows);
        int messages = (int) rows.exceptions().stream().filter(row -> row.isMessage() && row != admitted.review()).count();
        ingestMetrics.logsAccepted(messages);
        ingestMetrics.stored(new IngestMetrics.Batch(IngestMetrics.Signal.NATIVE, "report", (convertedAt - started) / 1e6,
                (System.nanoTime() - convertedAt) / 1e6, rows.telemetryRows(), body.length));
        if (project.organizationId() != null) {
            broadcast(project, permission, rows, Math.max(0, body.length - recordingBytes), recordingBytes);
        }
        recordingUploader.enqueue(rows.recordings());
        c.json(200, Map.of());
    }

    private ConvertedReport withoutHealthchecks(Project project, ConvertedReport rows) {
        Healthchecks.Filtered filtered = Healthchecks.filter(project, rows.endpoints(), rows.exceptions());
        if (filtered.dropped().isEmpty()) {
            return rows;
        }
        ingestMetrics.healthchecksDropped(IngestMetrics.Signal.NATIVE, filtered.dropped().size());
        return rows.withRequests(Healthchecks.dropSubtrees(rows.spans(), filtered.dropped(), Set.of()), filtered.endpoints());
    }

    /** A failure answers 500, on which the SDKs send the batch again. */
    private void store(Project project, ConvertedReport rows) {
        traced("report.insert.spans", () -> spanRepository.insertNative(rows.spans()));
        if (!rows.endpoints().isEmpty()) {
            traced("report.insert.endpoints", () -> endpointRepository.insert(rows.endpoints()));
        }
        if (!rows.tasks().isEmpty()) {
            traced("report.insert.tasks", () -> taskRepository.insert(rows.tasks()));
        }
        if (!rows.sessions().isEmpty()) {
            traced("report.upsert.sessions", () -> sessionRepository.upsert(rows.sessions()));
        }
        traced("report.insert.exceptions", () -> exceptionRepository.insert(rows.exceptions()));
        if (!rows.points().isEmpty()) {
            traced("report.insert.metric_points", () -> metricPointRepository.insert(rows.points()));
            metricRegistrar.registerNames(project.id(), rows.points().stream().map(MetricPoint::name)
                    .collect(Collectors.toSet()));
        }
    }

    private static void traced(String span, Runnable insert) {
        try (TracedSpan _ = Monitoring.startSpan(span)) {
            insert.run();
        }
    }

    private void broadcast(Project project, IngestPermission permission, ConvertedReport rows, int telemetryBytes,
            int recordingBytes) {
        ReportEvent event = ReportEvent.of(project.organizationId(), project.id()).withExceptions(rows.exceptions());
        if (permission.data()) {
            event = event.withData(rows.endpoints().size(), rows.tasks().size(), telemetryBytes);
        }
        if (permission.replay()) {
            event = event.withRecordings(rows.recordings().size(), recordingBytes);
        }
        reportHooks.broadcast(event);
    }
}
