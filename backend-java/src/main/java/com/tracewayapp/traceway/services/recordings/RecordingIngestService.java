package com.tracewayapp.traceway.services.recordings;

import com.tracewayapp.traceway.dto.ingest.RecordingSegment;
import com.tracewayapp.traceway.dto.ingest.RecordingsRequest;
import com.tracewayapp.traceway.error.ApiException;
import com.tracewayapp.traceway.models.projects.Project;
import com.tracewayapp.traceway.services.ingest.IngestMetrics;
import com.tracewayapp.traceway.services.ingest.IngestPermission;
import com.tracewayapp.traceway.services.ingest.IngestPermissions;
import com.tracewayapp.traceway.services.ingest.ReportEvent;
import com.tracewayapp.traceway.services.ingest.ReportListeners;
import com.tracewayapp.traceway.symbolicator.Symbolicator;
import com.tracewayapp.traceway.util.Uuids;
import java.util.ArrayList;
import java.util.List;
import org.springframework.stereotype.Service;

/**
 * Takes in the replay segments of the OpenTelemetry SDKs, which OTLP has no signal for. A segment names its exception by the
 * id the SDK gave it, which is also the stored id, so a clip and its exception may arrive in either order.
 */
@Service
public class RecordingIngestService {
    private static final int MAX_SEGMENTS = 100;

    private final IngestPermissions ingestPermissions;
    private final IngestMetrics ingestMetrics;
    private final ReportListeners reportListeners;
    private final RecordingUploader recordingUploader;
    private final Symbolicator symbolicator;

    RecordingIngestService(IngestPermissions ingestPermissions, IngestMetrics ingestMetrics, ReportListeners reportListeners,
            RecordingUploader recordingUploader, Symbolicator symbolicator) {
        this.ingestPermissions = ingestPermissions;
        this.ingestMetrics = ingestMetrics;
        this.reportListeners = reportListeners;
        this.recordingUploader = recordingUploader;
        this.symbolicator = symbolicator;
    }

    /** Queues the segments to be stored. */
    public void accept(Project project, RecordingsRequest upload) {
        if (upload.segments().isEmpty() || upload.segments().size() > MAX_SEGMENTS) {
            throw ApiException.badRequest("segments must hold between 1 and " + MAX_SEGMENTS + " recording segments");
        }
        IngestPermission permission = ingestPermissions.of(project);
        if (!permission.replay()) {
            ingestMetrics.planLimited(project.organizationId());
            return;
        }
        List<RecordingJob> jobs = jobs(project, permission, upload);
        if (project.organizationId() != null) {
            reportListeners.stored(ReportEvent.of(project.organizationId(), project.id())
                    .withRecordings(jobs.size(), jobs.stream().mapToInt(job -> job.body().length).sum()));
        }
        recordingUploader.enqueue(jobs);
    }

    private List<RecordingJob> jobs(Project project, IngestPermission permission, RecordingsRequest upload) {
        List<RecordingJob> jobs = new ArrayList<>();
        for (RecordingSegment segment : upload.segments()) {
            if (segment != null) {
                RecordingJob.of(symbolicator, project, segment, Uuids.parse(segment.exceptionId()), upload.debugIds())
                        // Without exceptions on the plan, a clip of one is only reachable as part of its session.
                        .filter(job -> permission.exceptions() || job.row().sessionId() != null)
                        .ifPresent(jobs::add);
            }
        }
        return jobs;
    }
}
