package com.tracewayapp.traceway.services.ingest.report;

import com.tracewayapp.traceway.dto.ingest.ReportRequest;
import com.tracewayapp.traceway.models.projects.Project;
import com.tracewayapp.traceway.monitoring.Monitoring;
import com.tracewayapp.traceway.monitoring.TracedSpan;
import com.tracewayapp.traceway.services.ingest.Healthchecks;
import com.tracewayapp.traceway.services.ingest.IngestMetrics;
import com.tracewayapp.traceway.services.ingest.IngestPermission;
import com.tracewayapp.traceway.services.ingest.IngestPermissions;
import com.tracewayapp.traceway.services.ingest.ReportEvent;
import com.tracewayapp.traceway.services.ingest.ReportListeners;
import com.tracewayapp.traceway.services.ingest.SourceMapped;
import com.tracewayapp.traceway.services.ingest.Stopwatch;
import com.tracewayapp.traceway.services.recordings.RecordingUploader;
import com.tracewayapp.traceway.symbolicator.Symbolicator;
import io.opentelemetry.context.Context;
import java.time.Instant;
import java.util.Set;
import org.springframework.stereotype.Service;

/** Takes in the batches of the native protocol. */
@Service
public class ReportIngestService {
    private final MessageThrottle messageThrottle;
    private final IngestPermissions ingestPermissions;
    private final IngestMetrics ingestMetrics;
    private final ReportWriter reportWriter;
    private final RecordingUploader recordingUploader;
    private final ReportListeners reportListeners;
    private final SourceMapped sourceMapped;
    private final Symbolicator symbolicator;

    ReportIngestService(MessageThrottle messageThrottle, IngestPermissions ingestPermissions, IngestMetrics ingestMetrics,
            ReportWriter reportWriter, RecordingUploader recordingUploader, ReportListeners reportListeners,
            SourceMapped sourceMapped, Symbolicator symbolicator) {
        this.messageThrottle = messageThrottle;
        this.ingestPermissions = ingestPermissions;
        this.ingestMetrics = ingestMetrics;
        this.reportWriter = reportWriter;
        this.recordingUploader = recordingUploader;
        this.reportListeners = reportListeners;
        this.sourceMapped = sourceMapped;
        this.symbolicator = symbolicator;
    }

    /**
     * @param bytes the size of the upload
     * @return how many messages were dropped because their sender has sent too many
     */
    public int store(Project project, String clientIp, ReportRequest report, int bytes) {
        MessageThrottle.Result admitted = messageThrottle.apply(project, clientIp, report, Instant.now());
        Stopwatch stopwatch = new Stopwatch();
        ConvertedReport converted = convert(project, clientIp, admitted);
        // Counted before the plan takes the recordings out, which are not telemetry either way.
        int recordingBytes = converted.recordingBytes();
        IngestPermission permission = ingestPermissions.of(project);
        ingestMetrics.reportPlan(project, permission);
        ConvertedReport rows = withoutHealthchecks(project, converted).permitted(permission);
        double convertMillis = stopwatch.lapMillis();

        reportWriter.store(project, rows);
        ingestMetrics.logsAccepted((int) rows.exceptions().stream()
                .filter(row -> row.isMessage() && row != admitted.review()).count());
        ingestMetrics.stored(new IngestMetrics.Batch(IngestMetrics.Signal.NATIVE, "report", convertMillis,
                stopwatch.lapMillis(), rows.telemetryRows(), bytes));
        tellListeners(project, permission, rows, Math.max(0, bytes - recordingBytes), recordingBytes);
        recordingUploader.enqueue(rows.recordings());
        return admitted.dropped();
    }

    private ConvertedReport convert(Project project, String clientIp, MessageThrottle.Result admitted) {
        Context parent = Context.current();
        ConvertedReport converted;
        try (TracedSpan _ = Monitoring.startSpan("report.convert_frames")) {
            converted = ReportConverter.convert(sourceMapped, symbolicator, project, clientIp, admitted.report(), parent);
        }
        if (admitted.review() != null) {
            converted.exceptions().add(admitted.review());
        }
        return converted;
    }

    private ConvertedReport withoutHealthchecks(Project project, ConvertedReport rows) {
        Healthchecks.Filtered filtered = Healthchecks.filter(project, rows.endpoints(), rows.exceptions());
        if (filtered.dropped().isEmpty()) {
            return rows;
        }
        ingestMetrics.healthchecksDropped(IngestMetrics.Signal.NATIVE, filtered.dropped().size());
        return rows.withRequests(Healthchecks.dropSubtrees(rows.spans(), filtered.dropped(), Set.of()), filtered.endpoints());
    }

    private void tellListeners(Project project, IngestPermission permission, ConvertedReport rows, int telemetryBytes,
            int recordingBytes) {
        if (project.organizationId() == null) {
            return;
        }
        ReportEvent event = ReportEvent.of(project.organizationId(), project.id()).withExceptions(rows.exceptions());
        if (permission.data()) {
            event = event.withData(rows.endpoints().size(), rows.tasks().size(), telemetryBytes);
        }
        if (permission.replay()) {
            event = event.withRecordings(rows.recordings().size(), recordingBytes);
        }
        reportListeners.stored(event);
    }
}
