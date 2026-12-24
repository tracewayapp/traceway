package com.tracewayapp.traceway.ingest.recordings;

import com.tracewayapp.traceway.auth.AuthContext;
import com.tracewayapp.traceway.http.Ctx;
import com.tracewayapp.traceway.http.Handler;
import com.tracewayapp.traceway.http.binding.Binder;
import com.tracewayapp.traceway.http.binding.GoType;
import com.tracewayapp.traceway.ingest.IngestBody;
import com.tracewayapp.traceway.ingest.IngestMetrics;
import com.tracewayapp.traceway.ingest.IngestPermission;
import com.tracewayapp.traceway.ingest.IngestPermissions;
import com.tracewayapp.traceway.ingest.ReportEvent;
import com.tracewayapp.traceway.ingest.ReportHooks;
import com.tracewayapp.traceway.json.GoJson;
import com.tracewayapp.traceway.middleware.Bodies;
import com.tracewayapp.traceway.projects.Project;
import com.tracewayapp.traceway.symbolication.Symbolicator;
import com.tracewayapp.traceway.util.Uuids;
import jakarta.inject.Inject;
import jakarta.inject.Singleton;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * {@code POST /api/recordings}: replay segments of the OpenTelemetry SDKs, which OTLP has no signal for. A segment names its
 * exception by the id the SDK gave it, which is also the stored id, so a clip and its exception may arrive in either order.
 */
@Singleton
public final class RecordingsHandler implements Handler {
    private static final int MAX_SEGMENTS = 100;

    private final IngestPermissions ingestPermissions;
    private final IngestMetrics ingestMetrics;
    private final ReportHooks reportHooks;
    private final RecordingUploader recordingUploader;
    private final Symbolicator symbolicator;

    @Inject
    RecordingsHandler(IngestPermissions ingestPermissions, IngestMetrics ingestMetrics, ReportHooks reportHooks,
            RecordingUploader recordingUploader, Symbolicator symbolicator) {
        this.ingestPermissions = ingestPermissions;
        this.ingestMetrics = ingestMetrics;
        this.reportHooks = reportHooks;
        this.recordingUploader = recordingUploader;
        this.symbolicator = symbolicator;
    }

    @GoType("clientcontrollers.RecordingsRequest")
    private record RecordingsRequest(
            Map<String, String> debugIds, @GoType("[]*clientmodels.ClientSessionRecording") List<Segment> segments) {}

    @Override
    public void handle(Ctx c) throws Exception {
        Project project = AuthContext.project(c);
        RecordingsRequest request;
        try {
            request = Binder.decode(IngestBody.of(c).readAll(), RecordingsRequest.class);
        } catch (IOException | Binder.BindException e) {
            Bodies.rejectIngestBindError(c, e, e.getMessage());
            return;
        }
        int count = request.segments() == null ? 0 : request.segments().size();
        if (count == 0 || count > MAX_SEGMENTS) {
            c.json(400, GoJson.error("segments must hold between 1 and 100 recording segments"));
            return;
        }
        IngestPermission permission = ingestPermissions.of(project);
        if (permission.replay()) {
            accept(project, permission, request);
        } else {
            ingestMetrics.planLimited(project.organizationId());
        }
        c.json(200, Map.of());
    }

    private void accept(Project project, IngestPermission permission, RecordingsRequest request) {
        List<RecordingJob> jobs = new ArrayList<>();
        for (Segment segment : request.segments()) {
            if (segment != null) {
                RecordingJob.of(symbolicator, project, segment, Uuids.parse(segment.exceptionId()), request.debugIds())
                        // Without exceptions on the plan, a clip of one is only reachable as part of its session.
                        .filter(job -> permission.exceptions() || job.row().sessionId() != null)
                        .ifPresent(jobs::add);
            }
        }
        if (project.organizationId() != null) {
            reportHooks.broadcast(ReportEvent.of(project.organizationId(), project.id())
                    .withRecordings(jobs.size(), jobs.stream().mapToInt(job -> job.body().length).sum()));
        }
        recordingUploader.enqueue(jobs);
    }
}
