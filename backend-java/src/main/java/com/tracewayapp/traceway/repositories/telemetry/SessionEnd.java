package com.tracewayapp.traceway.repositories.telemetry;

import com.tracewayapp.traceway.models.telemetry.Session;
import com.tracewayapp.traceway.models.telemetry.SessionRecording;
import java.time.Duration;
import java.time.Instant;
import java.util.List;

/**
 * When a session ended. The end a browser sends is only a hint, since a closing tab often sends nothing, so the end is
 * read off the replay segments that arrived.
 */
public final class SessionEnd {
    private SessionEnd() {}

    /** A session without activity for this long is over; the SDK's own inactivity timeout. */
    public static final Duration IDLE = Duration.ofMinutes(15);
    /** The SDK ends a session after an hour; what comes later under its id is a tab that woke up. */
    public static final Duration MAX_SPAN = Duration.ofMinutes(65);
    private static final Duration TOLERANCE = Duration.ofSeconds(1);

    /**
     * What the replay segments of a session say.
     *
     * @param last       the latest segment's end, null without segments
     * @param lastInSpan the latest end within {@link #MAX_SPAN} of the start
     * @param received   when the server got the latest segment
     */
    public record Activity(Instant last, Instant lastInSpan, Instant received) {}

    public static Session resolve(Session session, Activity activity, Instant now) {
        Instant start = session.startedAt();
        Instant recorded = session.endedAt();
        Instant limit = start.plus(MAX_SPAN);
        if (activity.last() == null) {
            return session.ending(recorded != null && recorded.isAfter(limit) ? limit : recorded,
                    Math.min(session.duration(), MAX_SPAN.toNanos()), false, limit);
        }
        Instant last = activity.last();
        boolean pastLimit = last.isAfter(limit);
        if (pastLimit) {
            last = activity.lastInSpan() == null ? start : activity.lastInSpan();
        }
        if (last.isBefore(start)) {
            last = start;
        }
        Instant end = recorded != null && recorded.isAfter(last) && recorded.isBefore(last.plus(IDLE)) ? recorded : last;
        if (end.isAfter(limit)) {
            end = limit;
        }
        boolean endedByRecord = recorded != null && !recorded.isBefore(last.minus(TOLERANCE));
        Instant received = activity.received() == null ? last : activity.received();
        boolean idle = pastLimit || Duration.between(received, now).compareTo(IDLE) >= 0;
        return session.ending(endedByRecord || idle ? end : null, Duration.between(start, end).toNanos(), true,
                pastLimit ? end : limit);
    }

    public static List<SessionRecording> segmentsUntil(List<SessionRecording> segments, Instant cutoff) {
        return segments.stream()
                .filter(segment -> !(segment.endedAt() == null ? segment.recordedAt() : segment.endedAt()).isAfter(cutoff))
                .toList();
    }
}
