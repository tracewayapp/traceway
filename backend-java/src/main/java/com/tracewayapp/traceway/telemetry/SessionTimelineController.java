package com.tracewayapp.traceway.telemetry;

import com.tracewayapp.traceway.auth.AuthContext;
import com.tracewayapp.traceway.http.Ctx;
import com.tracewayapp.traceway.http.HttpException;
import com.tracewayapp.traceway.telemetry.model.LogRecord;
import com.tracewayapp.traceway.telemetry.read.Breadcrumbs;
import com.tracewayapp.traceway.telemetry.read.LogReads;
import com.tracewayapp.traceway.telemetry.read.SpanReads;
import com.tracewayapp.traceway.util.Uuids;
import jakarta.inject.Inject;
import jakarta.inject.Singleton;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

/**
 * {@code session_timeline.controller.go}: the breadcrumbs of a session in a time window. Its console lines, navigation, clicks
 * and app events come from log records, its requests from CLIENT spans.
 */
@Singleton
final class SessionTimelineController {
    /** A session lasts at most about an hour; the window leaves room for clock skew. */
    private static final Duration MAX_WINDOW = Duration.ofHours(3);

    private final LogReads logReads;
    private final SpanReads spanReads;

    @Inject
    SessionTimelineController(LogReads logReads, SpanReads spanReads) {
        this.logReads = logReads;
        this.spanReads = spanReads;
    }

    void get(Ctx c) {
        UUID sessionId = Uuids.parse(c.param("sessionId"));
        if (sessionId == null) {
            throw HttpException.badRequest("Invalid session id");
        }
        Instant from = Requests.time(c.query("from"));
        Instant to = Requests.time(c.query("to"));
        if (from == null || to == null || to.isBefore(from)) {
            throw HttpException.badRequest("from and to must be RFC 3339 times, from before to");
        }
        if (Duration.between(from, to).compareTo(MAX_WINDOW) > 0) {
            throw HttpException.invalid("the timeline window can span at most 3 hours");
        }
        // The end is the anchor for the moments before an exception, the start for a whole session.
        String anchor = c.query("anchor", "start");
        if (!anchor.equals("start") && !anchor.equals("end")) {
            throw HttpException.badRequest("anchor must be start or end");
        }
        Breadcrumbs query = new Breadcrumbs(AuthContext.projectId(c), sessionId.toString(), from, to, Breadcrumbs.LIMIT,
                anchor.equals("end"));
        List<LogRecord> records = logReads.ofSession(query);
        List<SpanReads.SessionRequest> requests = spanReads.sessionRequests(query);
        c.json(200, SessionTimeline.of(query, records, requests));
    }
}
