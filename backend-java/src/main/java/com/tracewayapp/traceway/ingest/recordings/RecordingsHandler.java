package com.tracewayapp.traceway.ingest.recordings;

import com.tracewayapp.traceway.auth.AuthContext;
import com.tracewayapp.traceway.http.Ctx;
import com.tracewayapp.traceway.http.Handler;
import com.tracewayapp.traceway.http.binding.Binder;
import com.tracewayapp.traceway.http.binding.GoType;
import com.tracewayapp.traceway.ingest.IngestBody;
import com.tracewayapp.traceway.ingest.IngestMetrics;
import com.tracewayapp.traceway.ingest.IngestPermission;
import com.tracewayapp.traceway.ingest.ReportEvent;
import com.tracewayapp.traceway.ingest.ReportHooks;
import com.tracewayapp.traceway.json.GoJson;
import com.tracewayapp.traceway.middleware.Bodies;
import com.tracewayapp.traceway.projects.Project;
import com.tracewayapp.traceway.util.Uuids;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * {@code POST /api/recordings}: replay segments of the OpenTelemetry SDKs, which OTLP has no signal for. A segment names its
 * exception by the id the SDK gave it, which is also the stored id, so a clip and its exception may arrive in either order.
 */
public final class RecordingsHandler implements Handler {
    private static final int MAX_SEGMENTS = 100;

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
        IngestPermission permission = IngestPermission.of(project);
        if (permission.replay()) {
            accept(project, permission, request);
        } else {
            IngestMetrics.get().planLimited(project.organizationId());
        }
        c.json(200, Map.of());
    }

    private static void accept(Project project, IngestPermission permission, RecordingsRequest request) {
        List<RecordingJob> jobs = new ArrayList<>();
        for (Segment segment : request.segments()) {
            if (segment != null) {
                RecordingJob.of(project, segment, Uuids.parse(segment.exceptionId()), request.debugIds())
                        // Without exceptions on the plan, a clip of one is only reachable as part of its session.
                        .filter(job -> permission.exceptions() || job.row().sessionId() != null)
                        .ifPresent(jobs::add);
            }
        }
        if (project.organizationId() != null) {
            ReportHooks.broadcast(ReportEvent.of(project.organizationId(), project.id())
                    .withRecordings(jobs.size(), jobs.stream().mapToInt(job -> job.body().length).sum()));
        }
        RecordingUploader.enqueue(jobs);
    }
}
