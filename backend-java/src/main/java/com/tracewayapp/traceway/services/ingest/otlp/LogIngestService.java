package com.tracewayapp.traceway.services.ingest.otlp;

import com.tracewayapp.traceway.models.projects.Project;
import com.tracewayapp.traceway.models.telemetry.ExceptionStackTrace;
import com.tracewayapp.traceway.models.telemetry.LogRecord;
import com.tracewayapp.traceway.repositories.telemetry.ExceptionRepository;
import com.tracewayapp.traceway.repositories.telemetry.LogRecordRepository;
import com.tracewayapp.traceway.repositories.telemetry.LogRows;
import com.tracewayapp.traceway.repositories.telemetry.SessionRepository;
import com.tracewayapp.traceway.services.clientmetrics.Client;
import com.tracewayapp.traceway.services.clientmetrics.ClientMetrics;
import com.tracewayapp.traceway.services.clientmetrics.Observation;
import com.tracewayapp.traceway.services.clientmetrics.Sender;
import com.tracewayapp.traceway.services.ingest.CaptureProgress;
import com.tracewayapp.traceway.services.ingest.ClientSide;
import com.tracewayapp.traceway.services.ingest.IngestMetrics;
import com.tracewayapp.traceway.services.ingest.IngestPermission;
import com.tracewayapp.traceway.services.ingest.IngestPermissions;
import com.tracewayapp.traceway.services.ingest.ReportEvent;
import com.tracewayapp.traceway.services.ingest.ReportListeners;
import com.tracewayapp.traceway.services.ingest.Stopwatch;
import com.tracewayapp.traceway.services.recordings.RecordingReasons;
import com.tracewayapp.traceway.symbolicator.Symbolicator;
import io.opentelemetry.proto.collector.logs.v1.ExportLogsPartialSuccess;
import io.opentelemetry.proto.collector.logs.v1.ExportLogsServiceRequest;
import io.opentelemetry.proto.collector.logs.v1.ExportLogsServiceResponse;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import org.springframework.stereotype.Service;

/** Takes in log records, and the issues, sessions and metrics that browser and mobile SDKs send as log events. */
@Service
public class LogIngestService {
    private final LogThrottle logThrottle;
    private final IngestPermissions ingestPermissions;
    private final IngestMetrics ingestMetrics;
    private final LogRecordRepository logRecordRepository;
    private final SessionRepository sessionRepository;
    private final CaptureProgress captureProgress;
    private final ExceptionRepository exceptionRepository;
    private final ClientMetrics clientMetrics;
    private final ReportListeners reportListeners;
    private final RecordingReasons recordingReasons;
    private final Symbolicator symbolicator;

    LogIngestService(LogThrottle logThrottle, IngestPermissions ingestPermissions, IngestMetrics ingestMetrics,
            LogRecordRepository logRecordRepository, SessionRepository sessionRepository, CaptureProgress captureProgress,
            ExceptionRepository exceptionRepository, ClientMetrics clientMetrics, ReportListeners reportListeners,
            RecordingReasons recordingReasons, Symbolicator symbolicator) {
        this.logThrottle = logThrottle;
        this.ingestPermissions = ingestPermissions;
        this.ingestMetrics = ingestMetrics;
        this.logRecordRepository = logRecordRepository;
        this.sessionRepository = sessionRepository;
        this.captureProgress = captureProgress;
        this.exceptionRepository = exceptionRepository;
        this.clientMetrics = clientMetrics;
        this.reportListeners = reportListeners;
        this.recordingReasons = recordingReasons;
        this.symbolicator = symbolicator;
    }

    public ExportLogsServiceResponse store(Project project, Sender sender, Export<ExportLogsServiceRequest> export) {
        IngestPermission permission = ingestPermissions.of(project);
        if (!ClientSide.is(project) && permission.data() && export.protobuf() != null
                && storePlain(project, permission, export.protobuf())) {
            return ExportLogsServiceResponse.getDefaultInstance();
        }
        return store(project, sender, permission, export.batch(), export.bytes());
    }

    /** False, with nothing stored, when the logs are more than rows or the store takes rows only as objects. */
    private boolean storePlain(Project project, IngestPermission permission, byte[] export) {
        Stopwatch stopwatch = new Stopwatch();
        try (LogRows rows = logRecordRepository.newRows(project.id())) {
            if (rows == null || !PlainLogs.read(project, export, rows)) {
                return false;
            }
            double convertMillis = stopwatch.lapMillis();
            int count = rows.count();
            ingestMetrics.logsReceived(count);
            ingestMetrics.reportPlan(project, permission);
            StoreFailures.storing("log records", rows::insert);
            ingestMetrics.logsAccepted(count);
            ingestMetrics.stored(new IngestMetrics.Batch(IngestMetrics.Signal.LOGS, "log_records", convertMillis,
                    stopwatch.lapMillis(), count, export.length));
            tellListeners(project, permission, List.of(), export.length);
            return true;
        }
    }

    private ExportLogsServiceResponse store(Project project, Sender sender, IngestPermission permission,
            ExportLogsServiceRequest export, int bytes) {
        LogThrottle.Result admitted = logThrottle.apply(project, sender.address(), export, Instant.now());
        Stopwatch stopwatch = new Stopwatch();
        ConvertedLogs converted = LogConverter.convert(symbolicator, project, sender.address(), admitted.export());
        double convertMillis = stopwatch.lapMillis();

        List<LogRecord> records = permission.data() ? converted.records() : List.of();
        List<ExceptionStackTrace> exceptions = new ArrayList<>();
        if (permission.exceptions()) {
            exceptions.addAll(converted.exceptions());
            if (admitted.review() != null) {
                exceptions.add(admitted.review());
            }
        }
        ingestMetrics.reportPlan(project, permission);
        store(project, records, converted, exceptions);
        if (permission.data()) {
            observe(project, sender, converted.observations());
        }
        ingestMetrics.stored(new IngestMetrics.Batch(IngestMetrics.Signal.LOGS, "log_records", convertMillis,
                stopwatch.lapMillis(), records.size(), bytes));
        tellListeners(project, permission, exceptions, bytes);
        return response(admitted.dropped());
    }

    /**
     * Every write that can fail runs in the order that makes a retried export harmless: the upserts of the recording reasons
     * come before the log records, which a second attempt would store twice, and the exceptions go last, because a retry must
     * not find them written.
     */
    private void store(Project project, List<LogRecord> records, ConvertedLogs converted, List<ExceptionStackTrace> exceptions) {
        StoreFailures.storing("session recording reasons", () -> recordingReasons.store(records));
        StoreFailures.storing("log records", () -> logRecordRepository.insert(records));
        ingestMetrics.logsAccepted(records.size());
        StoreFailures.storing("sessions", () -> sessionRepository.upsert(converted.sessions()));
        captureProgress.dataReceived(project.id(), records.stream()
                .filter(record -> !record.logAttributes().getOrDefault(Events.NAME, "").startsWith("traceway.capture."))
                .map(record -> record.logAttributes().getOrDefault(CaptureProgress.IDS_ATTRIBUTE, "")).toList());
        StoreFailures.storing("exceptions", () -> exceptionRepository.insert(exceptions));
    }

    /**
     * Into memory only, and only once nothing before it can still answer 503: a retried export would observe the same events
     * again.
     */
    private void observe(Project project, Sender sender, List<Observation> observations) {
        if (observations.isEmpty()) {
            return;
        }
        Client client = clientMetrics.clientOf(sender);
        Instant now = Instant.now();
        observations.forEach(observation -> clientMetrics.pipeline().observe(project.id(), observation, client, now));
    }

    private void tellListeners(Project project, IngestPermission permission, List<ExceptionStackTrace> exceptions, int bytes) {
        if (project.organizationId() == null || !permission.data() && exceptions.isEmpty()) {
            return;
        }
        ReportEvent event = ReportEvent.of(project.organizationId(), project.id()).withExceptions(exceptions);
        reportListeners.stored(permission.data() ? event.withData(0, 0, bytes) : event);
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
