package com.tracewayapp.traceway.services.ingest.report;

import com.tracewayapp.traceway.dto.ingest.ReportRequest;
import com.tracewayapp.traceway.models.projects.Project;
import com.tracewayapp.traceway.models.telemetry.Endpoint;
import com.tracewayapp.traceway.models.telemetry.ExceptionStackTrace;
import com.tracewayapp.traceway.models.telemetry.MetricPoint;
import com.tracewayapp.traceway.models.telemetry.SessionUpsert;
import com.tracewayapp.traceway.models.telemetry.Task;
import com.tracewayapp.traceway.monitoring.Monitoring;
import com.tracewayapp.traceway.monitoring.TracedSpan;
import com.tracewayapp.traceway.repositories.telemetry.SpanWrite;
import com.tracewayapp.traceway.services.ingest.SourceMapped;
import com.tracewayapp.traceway.services.ingest.hash.ExceptionHash;
import com.tracewayapp.traceway.services.recordings.RecordingJob;
import com.tracewayapp.traceway.services.sdkconfig.SdkFrameworks;
import com.tracewayapp.traceway.symbolicator.Symbolicator;
import com.tracewayapp.traceway.util.Uuids;
import io.opentelemetry.context.Context;
import io.opentelemetry.context.Scope;
import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;

/**
 * Turns a native report into rows. The protocol knows endpoint and task runs with a flat list of spans; each run is stored
 * as the root span of a trace of its own, so it reads like any other trace.
 */
final class ReportConverter {
    private static final int KIND_INTERNAL = 1;
    private static final int KIND_SERVER = 2;
    private static final int STATUS_ERROR = 2;

    private final SourceMapped sourceMapped;
    private final Symbolicator symbolicator;
    private final Project project;
    private final String clientIp;
    private final ReportRequest request;
    private final Context parent;
    private final ConvertedReport rows = ConvertedReport.empty();
    /** The stored id of each exception by the recording id its sender gave it. */
    private final Map<String, UUID> recordedExceptions = new HashMap<>();

    private ReportConverter(SourceMapped sourceMapped, Symbolicator symbolicator, Project project, String clientIp,
            ReportRequest request, Context parent) {
        this.sourceMapped = sourceMapped;
        this.symbolicator = symbolicator;
        this.project = project;
        this.clientIp = clientIp;
        this.request = request;
        this.parent = parent;
    }

    /** @param parent what the spans of resolving stack traces belong to, next to the one of the conversion */
    static ConvertedReport convert(SourceMapped sourceMapped, Symbolicator symbolicator, Project project, String clientIp,
            ReportRequest request, Context parent) {
        ReportConverter converter = new ReportConverter(sourceMapped, symbolicator, project, clientIp, request, parent);
        request.collectionFrames().forEach(converter::add);
        return converter.rows;
    }

    private void add(ReportRequest.Frame frame) {
        frame.sessions().forEach(session -> rows.sessions().add(session(session)));
        for (ReportRequest.Run run : frame.traces()) {
            if (run != null) {
                add(run);
            }
        }
        try (Scope _ = parent.makeCurrent(); TracedSpan _ = Monitoring.startSpan("report.resolve_stack_traces")) {
            frame.stackTraces().forEach(this::add);
        }
        frame.metrics().forEach(metric -> rows.points().add(point(metric)));
        for (var segment : frame.sessionRecordings()) {
            if (segment != null) {
                UUID exceptionId = recordedExceptions.get(segment.exceptionId());
                RecordingJob.of(symbolicator, project, segment, exceptionId, null).ifPresent(rows.recordings()::add);
            }
        }
    }

    private SessionUpsert session(ReportRequest.Session sent) {
        UUID id = Uuids.parse(sent.id());
        Map<String, String> attributes = new HashMap<>(sent.attributes());
        if (SdkFrameworks.supportsRemoteConfig(project.framework())) {
            attributes.put("traceway.sdk.generation", "1");
        }
        if (!clientIp.isEmpty()) {
            attributes.put("client.ip", clientIp);
        }
        return new SessionUpsert(id == null ? Uuids.random() : id, project.id(), sent.startedAt(), sent.endedAt(),
                length(sent.startedAt(), sent.endedAt()), clientIp.isEmpty() ? sent.clientIP() : clientIp, attributes,
                request.appVersion(), request.serverName(), "");
    }

    /** Nanoseconds, 0 for a session that has not ended or ends before it starts. */
    private static long length(Instant start, Instant end) {
        if (end == null || !end.isAfter(start)) {
            return 0;
        }
        try {
            return Duration.between(start, end).toNanos();
        } catch (ArithmeticException tooLong) {
            return Long.MAX_VALUE;
        }
    }

    private void add(ReportRequest.Run run) {
        UUID id = idOrNew(run.id());
        String runId = hex(id);
        if (run.isTask()) {
            rows.tasks().add(new Task(id, project.id(), run.endpoint(), run.duration(), run.recordedAt(), run.clientIP(),
                    run.attributes(), request.appVersion(), request.serverName(), runId, runId, "", true));
        } else {
            short status = (short) run.statusCode();
            rows.endpoints().add(new Endpoint(id, project.id(), status == 404 ? "UNMATCHED" : run.endpoint(), run.duration(),
                    run.recordedAt(), status, (int) run.bodySize(), run.clientIP(), run.attributes(), request.appVersion(),
                    request.serverName(), runId, runId, "", "true".equals(run.attributes().get("traceway.is_stream")), true));
        }
        rows.spans().add(new SpanWrite(project.id(), runId, runId, "", run.endpoint(), run.recordedAt(), run.duration(),
                run.isTask() ? KIND_INTERNAL : KIND_SERVER, run.statusCode() >= 500 ? STATUS_ERROR : 0, request.serverName(), "",
                run.attributes(), null, null));
        run.children().forEach(child -> rows.spans().add(span(child, runId)));
    }

    /** A span that names no parent hangs under the run's own span. */
    private SpanWrite span(ReportRequest.Child child, String runId) {
        UUID parent = usable(child.parentSpanId());
        return new SpanWrite(project.id(), runId, hex(idOrNew(child.id())), parent == null ? runId : hex(parent), child.name(),
                child.startTime(), child.duration(), 0, 0, request.serverName(), "", child.attributes(), null, null);
    }

    private void add(ReportRequest.StackTrace sent) {
        String trace = sourceMapped.resolve(project, sent.stackTrace(), sent.debugIds(), request.proguardUuid());
        UUID run = usable(sent.traceId());
        String runId = run == null ? "" : hex(run);
        ExceptionStackTrace exception = new ExceptionStackTrace(Uuids.random(), project.id(), runId, runId,
                sent.isTask() ? "task" : "endpoint", ExceptionHash.of(trace, sent.isMessage()), trace, sent.recordedAt(),
                sent.attributes(), request.appVersion(), request.serverName(), sent.isMessage(), Uuids.parse(sent.sessionId()));
        if (!sent.sessionRecordingId().isEmpty()) {
            recordedExceptions.put(sent.sessionRecordingId(), exception.id());
        }
        rows.exceptions().add(exception);
    }

    private MetricPoint point(ReportRequest.Metric metric) {
        Map<String, String> tags = new HashMap<>(metric.tags());
        if (!request.serverName().isEmpty()) {
            tags.put("server_name", request.serverName());
        }
        return new MetricPoint(project.id(), metric.name(), metric.value(), tags, metric.recordedAt());
    }

    private static UUID usable(String text) {
        UUID id = Uuids.parse(text);
        return id == null || Uuids.isNil(id) ? null : id;
    }

    private static UUID idOrNew(String text) {
        UUID id = usable(text);
        return id == null ? Uuids.random() : id;
    }

    private static String hex(UUID id) {
        return id.toString().replace("-", "");
    }
}
