package com.tracewayapp.traceway.ingest.report;

import com.tracewayapp.traceway.ingest.ClientLogLimiter;
import com.tracewayapp.traceway.ingest.ClientSide;
import com.tracewayapp.traceway.ingest.IngestMetrics;
import com.tracewayapp.traceway.projects.Project;
import com.tracewayapp.traceway.telemetry.model.ExceptionStackTrace;
import com.tracewayapp.traceway.util.Uuids;
import jakarta.inject.Inject;
import jakarta.inject.Singleton;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

/** Holds the messages of a client-side project's report to the log allowance of its sender. */
@Singleton
final class MessageThrottle {
    private final IngestMetrics ingestMetrics;

    @Inject
    MessageThrottle(IngestMetrics ingestMetrics) {
        this.ingestMetrics = ingestMetrics;
    }

    /** @param review the issue about the sender's volume, or null */
    record Result(ReportRequest request, int dropped, ExceptionStackTrace review) {}

    Result apply(ClientLogLimiter limiter, Project project, String clientIp, ReportRequest request, Instant now) {
        int sent = (int) request.collectionFrames().stream().flatMap(frame -> frame.stackTraces().stream())
                .filter(ReportRequest.StackTrace::isMessage).count();
        ingestMetrics.logsReceived(sent);
        if (!ClientSide.is(project)) {
            return new Result(request, 0, null);
        }
        ClientLogLimiter.Admission admission = limiter.admit(project.id(), clientIp, sent, 0, now);
        int dropped = sent - admission.ordinary();
        ingestMetrics.logsDropped(dropped, admission.saturated());
        if (dropped == 0) {
            return new Result(request, 0, null);
        }
        int room = admission.ordinary();
        ExceptionStackTrace review = null;
        List<ReportRequest.Frame> frames = new ArrayList<>();
        for (ReportRequest.Frame frame : request.collectionFrames()) {
            List<ReportRequest.StackTrace> kept = new ArrayList<>();
            for (ReportRequest.StackTrace row : frame.stackTraces()) {
                if (!row.isMessage() || room > 0) {
                    room -= row.isMessage() ? 1 : 0;
                    kept.add(row);
                } else if (admission.flagged() && review == null) {
                    review = limiter.review(project.id(), clientIp, dropped, Uuids.parse(row.sessionId()), row.attributes());
                }
            }
            frames.add(frame.withStackTraces(kept));
        }
        return new Result(request.withFrames(frames), dropped, review);
    }
}
