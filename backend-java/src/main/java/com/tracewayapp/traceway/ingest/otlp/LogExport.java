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
import com.tracewayapp.traceway.ingest.IngestPermissions;
import com.tracewayapp.traceway.ingest.ReportEvent;
import com.tracewayapp.traceway.ingest.ReportHooks;
import com.tracewayapp.traceway.ingest.client.ClientMetrics;
import com.tracewayapp.traceway.ingest.sessions.RecordingReasons;
import com.tracewayapp.traceway.projects.Project;
import com.tracewayapp.traceway.symbolication.Symbolicator;
import com.tracewayapp.traceway.telemetry.model.ExceptionStackTrace;
import com.tracewayapp.traceway.telemetry.model.LogRecord;
import com.tracewayapp.traceway.telemetry.store.ExceptionRepository;
import com.tracewayapp.traceway.telemetry.store.LogRecordRepository;
import com.tracewayapp.traceway.telemetry.store.SessionRepository;
import io.opentelemetry.proto.collector.logs.v1.ExportLogsPartialSuccess;
import io.opentelemetry.proto.collector.logs.v1.ExportLogsServiceRequest;
import io.opentelemetry.proto.collector.logs.v1.ExportLogsServiceResponse;
import jakarta.inject.Inject;
import jakarta.inject.Singleton;

import java.io.IOException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

/** {@code POST /api/otel/v1/logs}. */
@Singleton
public final class LogExport implements Handler {
    private final IngestPermissions ingestPermissions;
    private final IngestMetrics ingestMetrics;
    private final LogRecordRepository logRecordRepository;
    private final SessionRepository sessionRepository;
    private final CaptureProgress captureProgress;
    private final ExceptionRepository exceptionRepository;
    private final ClientMetrics clientMetrics;
    private final ReportHooks reportHooks;
    private final RecordingReasons recordingReasons;
    private final Symbolicator symbolicator;

    @Inject
    LogExport(IngestPermissions ingestPermissions, IngestMetrics ingestMetrics, LogRecordRepository logRecordRepository,
            SessionRepository sessionRepository, CaptureProgress captureProgress, ExceptionRepository exceptionRepository,
            ClientMetrics clientMetrics, ReportHooks reportHooks, RecordingReasons recordingReasons, Symbolicator symbolicator) {
        this.ingestPermissions = ingestPermissions;
        this.ingestMetrics = ingestMetrics;
        this.logRecordRepository = logRecordRepository;
        this.sessionRepository = sessionRepository;
        this.captureProgress = captureProgress;
        this.exceptionRepository = exceptionRepository;
        this.clientMetrics = clientMetrics;
        this.reportHooks = reportHooks;
        this.recordingReasons = recordingReasons;
        this.symbolicator = symbolicator;
    }

    @Override
    public void handle(Ctx c) throws Exception {
        Project project = AuthContext.project(c);
        IngestPermission permission = ingestPermissions.of(project);
        OtlpHttp.Decoded<ExportLogsServiceRequest> export;
        try {
            export = OtlpHttp.decode(c, IngestMiddleware.MAX_OTLP_BYTES, ExportLogsServiceRequest.getDefaultInstance(), true);
        } catch (IOException e) {
            OtlpHttp.reject(c, e);
            return;
        }
        LogThrottle.Result admitted =
                LogThrottle.apply(ingestMetrics, ClientLogLimiter.shared(), project, c.clientIP(), export.request(), Instant
                .now());
        Storing timer = new Storing();
        ConvertedLogs converted = LogConverter.convert(symbolicator, project, c.clientIP(), admitted.request());
        double convertMillis = timer.lapMillis();

        List<LogRecord> records = permission.data() ? converted.records() : List.of();
        List<ExceptionStackTrace> exceptions = new ArrayList<>();
        if (permission.exceptions()) {
            exceptions.addAll(converted.exceptions());
            if (admitted.review() != null) {
                exceptions.add(admitted.review());
            }
        }
        ingestMetrics.reportPlan(project, permission);
        if (!store(c, project, records, converted, exceptions)) {
            return;
        }
        if (permission.data()) {
            observe(c, project, converted.observations());
        }
        ingestMetrics.stored(new IngestMetrics.Batch(IngestMetrics.Signal.LOGS, "log_records", convertMillis, timer.lapMillis(),
                records.size(), export.bytes()));
        broadcast(project, permission, exceptions, export.bytes());
        OtlpHttp.respond(c, response(admitted.dropped()));
    }

    /**
     * Every write that can fail runs in the order that makes a retried export harmless: the upserts of the recording reasons
     * come before the log records, which a second attempt would store twice, and the exceptions go last, because a retry must
     * not find them written. False when a write failed; the answer is then written.
     */
    private boolean store(Ctx c, Project project, List<LogRecord> records, ConvertedLogs converted,
            List<ExceptionStackTrace> exceptions) {
        String stage = "session recording reasons";
        try {
            recordingReasons.store(records);
            stage = "log records";
            logRecordRepository.insert(records);
            ingestMetrics.logsAccepted(records.size());
            stage = "sessions";
            sessionRepository.upsert(converted.sessions());
            captureProgress.dataReceived(project.id(), records.stream()
                    .filter(record -> !record.logAttributes().getOrDefault(Events.NAME, "").startsWith("traceway.capture."))
                    .map(record -> record.logAttributes().getOrDefault(CaptureProgress.IDS_ATTRIBUTE, "")).toList());
            stage = "exceptions";
            exceptionRepository.insert(exceptions);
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
    private void observe(Ctx c, Project project, List<Observation> observations) {
        if (observations.isEmpty()) {
            return;
        }
        Client client = clientMetrics.clientOf(c);
        Instant now = Instant.now();
        observations.forEach(observation -> clientMetrics.pipeline().observe(project.id(), observation, client, now));
    }

    private void broadcast(Project project, IngestPermission permission, List<ExceptionStackTrace> exceptions, int bytes) {
        if (project.organizationId() == null || !(permission.data() || !exceptions.isEmpty())) {
            return;
        }
        ReportEvent event = ReportEvent.of(project.organizationId(), project.id()).withExceptions(exceptions);
        reportHooks.broadcast(permission.data() ? event.withData(0, 0, bytes) : event);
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
