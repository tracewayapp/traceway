package com.tracewayapp.traceway.services.ingest.report;

import com.tracewayapp.traceway.dto.ingest.ReportRequest;
import com.tracewayapp.traceway.models.projects.Project;
import com.tracewayapp.traceway.models.telemetry.ExceptionStackTrace;
import com.tracewayapp.traceway.services.ingest.ClientLogLimiter;
import com.tracewayapp.traceway.services.ingest.ClientSide;
import com.tracewayapp.traceway.services.ingest.IngestMetrics;
import com.tracewayapp.traceway.util.Uuids;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import org.jspecify.annotations.Nullable;
import org.springframework.stereotype.Service;

/** Holds the messages of a client-side project's report to the log allowance of its sender. */
@Service
class MessageThrottle {
    private final ClientLogLimiter limiter;
    private final IngestMetrics ingestMetrics;

    MessageThrottle(ClientLogLimiter limiter, IngestMetrics ingestMetrics) {
        this.limiter = limiter;
        this.ingestMetrics = ingestMetrics;
    }

    /**
     * The report without the messages over the limit.
     *
     * @param review the issue to file about them, or null
     */
    record Result(ReportRequest report, int dropped, @Nullable ExceptionStackTrace review) {}

    Result apply(Project project, String clientIp, ReportRequest report, Instant now) {
        int sent = (int) report.collectionFrames().stream().flatMap(frame -> frame.stackTraces().stream())
                .filter(ReportRequest.StackTrace::isMessage).count();
        ingestMetrics.logsReceived(sent);
        if (!ClientSide.is(project)) {
            return new Result(report, 0, null);
        }
        ClientLogLimiter.Admission admission = limiter.admit(project.id(), clientIp, sent, 0, now);
        int dropped = sent - admission.ordinary();
        ingestMetrics.logsDropped(dropped, admission.saturated());
        if (dropped == 0) {
            return new Result(report, 0, null);
        }
        int room = admission.ordinary();
        ExceptionStackTrace review = null;
        List<ReportRequest.Frame> frames = new ArrayList<>();
        for (ReportRequest.Frame frame : report.collectionFrames()) {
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
        return new Result(report.withFrames(frames), dropped, review);
    }
}
