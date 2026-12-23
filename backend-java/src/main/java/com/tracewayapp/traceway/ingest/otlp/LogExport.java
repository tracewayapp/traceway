package com.tracewayapp.traceway.ingest.otlp;

import com.tracewayapp.traceway.auth.AuthContext;
import com.tracewayapp.traceway.clientmetrics.Client;
import com.tracewayapp.traceway.clientmetrics.Observation;
import com.tracewayapp.traceway.http.Ctx;
import com.tracewayapp.traceway.http.Handler;
import com.tracewayapp.traceway.ingest.CaptureProgress;
import com.tracewayapp.traceway.ingest.ClientLogLimiter;
import com.tracewayapp.traceway.ingest.IngestMetrics;
import com.tracewayapp.traceway.ingest.IngestMiddleware;
import com.tracewayapp.traceway.ingest.IngestPermission;
import com.tracewayapp.traceway.ingest.ReportEvent;
import com.tracewayapp.traceway.ingest.ReportHooks;
import com.tracewayapp.traceway.ingest.client.ClientMetrics;
import com.tracewayapp.traceway.ingest.sessions.RecordingReasons;
import com.tracewayapp.traceway.projects.Project;
import com.tracewayapp.traceway.telemetry.model.ExceptionStackTrace;
import com.tracewayapp.traceway.telemetry.model.LogRecord;
import com.tracewayapp.traceway.telemetry.store.ExceptionRepository;
import com.tracewayapp.traceway.telemetry.store.LogRecordRepository;
import com.tracewayapp.traceway.telemetry.store.SessionRepository;
import io.opentelemetry.proto.collector.logs.v1.ExportLogsPartialSuccess;
import io.opentelemetry.proto.collector.logs.v1.ExportLogsServiceRequest;
import io.opentelemetry.proto.collector.logs.v1.ExportLogsServiceResponse;

import java.io.IOException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

/** {@code POST /api/otel/v1/logs}. */
public final class LogExport implements Handler {
    @Override
    public void handle(Ctx c) throws Exception {
        Project project = AuthContext.project(c);
        IngestPermission permission = IngestPermission.of(project);
        OtlpHttp.Decoded<ExportLogsServiceRequest> export;
        try {
            export = OtlpHttp.decode(c, IngestMiddleware.MAX_OTLP_BYTES, ExportLogsServiceRequest.getDefaultInstance(), true);
        } catch (IOException e) {
            OtlpHttp.reject(c, e);
            return;
        }
        LogThrottle.Result admitted =
                LogThrottle.apply(ClientLogLimiter.shared(), project, c.clientIP(), export.request(), Instant.now());
        Storing timer = new Storing();
        ConvertedLogs converted = LogConverter.convert(project, c.clientIP(), admitted.request());
        double convertMillis = timer.lapMillis();

        List<LogRecord> records = permission.data() ? converted.records() : List.of();
        List<ExceptionStackTrace> exceptions = new ArrayList<>();
        if (permission.exceptions()) {
            exceptions.addAll(converted.exceptions());
            if (admitted.review() != null) {
                exceptions.add(admitted.review());
            }
        }
        IngestMetrics.reportPlan(project, permission);
        if (!store(c, project, records, converted, exceptions)) {
            return;
        }
        if (permission.data()) {
            observe(c, project, converted.observations());
        }
        IngestMetrics.get().stored(new IngestMetrics.Batch(IngestMetrics.Signal.LOGS, "log_records", convertMillis, timer.lapMillis(),
                records.size(), export.bytes()));
        broadcast(project, permission, exceptions, export.bytes());
        OtlpHttp.respond(c, response(admitted.dropped()));
    }

    /**
     * Every write that can fail runs in the order that makes a retried export harmless: the upserts of the recording reasons
     * come before the log records, which a second attempt would store twice, and the exceptions go last, because a retry must
     * not find them written. False when a write failed; the answer is then written.
     */
    private static boolean store(Ctx c, Project project, List<LogRecord> records, ConvertedLogs converted,
            List<ExceptionStackTrace> exceptions) {
        String stage = "session recording reasons";
        try {
            RecordingReasons.store(records);
            stage = "log records";
            LogRecordRepository.get().insert(records);
            IngestMetrics.get().logsAccepted(records.size());
            stage = "sessions";
            SessionRepository.get().upsert(converted.sessions());
            CaptureProgress.dataReceived(project.id(), records.stream()
                    .filter(record -> !record.logAttributes().getOrDefault(Events.NAME, "").startsWith("traceway.capture."))
                    .map(record -> record.logAttributes().getOrDefault(CaptureProgress.IDS_ATTRIBUTE, "")).toList());
            stage = "exceptions";
            ExceptionRepository.get().insert(exceptions);
            return true;
        } catch (RuntimeException e) {
            Storing.abort(c, stage, e);
            return false;
        }
    }

    /**
     * Into memory only, and only once nothing before it can still answer 503: a retried export would observe the same events
     * again.
     */
    private static void observe(Ctx c, Project project, List<Observation> observations) {
        if (observations.isEmpty()) {
            return;
        }
        Client client = ClientMetrics.clientOf(c);
        Instant now = Instant.now();
        observations.forEach(observation -> ClientMetrics.pipeline().observe(project.id(), observation, client, now));
    }

    private static void broadcast(Project project, IngestPermission permission, List<ExceptionStackTrace> exceptions, int bytes) {
        if (project.organizationId() == null || !(permission.data() || !exceptions.isEmpty())) {
            return;
        }
        ReportEvent event = ReportEvent.of(project.organizationId(), project.id()).withExceptions(exceptions);
        ReportHooks.broadcast(permission.data() ? event.withData(0, 0, bytes) : event);
    }

    private static ExportLogsServiceResponse response(int dropped) {
        if (dropped == 0) {
            return ExportLogsServiceResponse.getDefaultInstance();
        }
        return ExportLogsServiceResponse.newBuilder().setPartialSuccess(ExportLogsPartialSuccess.newBuilder()
                .setRejectedLogRecords(dropped)
                .setErrorMessage("Client log rate limit exceeded; excess records discarded")).build();
    }
}
