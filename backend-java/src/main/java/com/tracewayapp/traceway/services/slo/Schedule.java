package com.tracewayapp.traceway.services.slo;

import com.tracewayapp.traceway.models.slo.Slo;
import com.tracewayapp.traceway.repositories.telemetry.SliReads;
import java.time.Duration;
import java.time.Instant;

/** How far back a tick computes an objective again, because its telemetry arrives late. */
final class Schedule {
    /** What every tick covers. */
    static final Duration LATE_DATA = Duration.ofMinutes(10);
    /** How often the pass for late exports runs, and how late an export may be. */
    private static final Duration ARRIVAL_PASS = Duration.ofMinutes(15);
    private static final Duration EXPORT_SLACK = Duration.ofHours(1);
    /** A phone reports a crash when the app is opened again. */
    private static final Duration CRASH_PASS = Duration.ofHours(24);
    static final Duration CRASH_HORIZON = Duration.ofHours(72);

    private Schedule() {}

    static Duration horizon(Slo slo, Instant now) {
        boolean sessions = slo.sliKind().equals("session");
        if (sessions && passDue(slo.id(), CRASH_PASS, slo.computedAt(), now)) {
            return CRASH_HORIZON;
        }
        if (!passDue(slo.id(), ARRIVAL_PASS, slo.computedAt(), now)) {
            return LATE_DATA;
        }
        return switch (slo.sliKind()) {
            case "session" -> SliReads.SESSION_EXCEPTION_SLACK.plus(ARRIVAL_PASS).plus(LATE_DATA);
            case "task" -> SliReads.TASK_EXCEPTION_SLACK.plus(ARRIVAL_PASS).plus(LATE_DATA);
            default -> EXPORT_SLACK.plus(ARRIVAL_PASS);
        };
    }

    /**
     * Whether the objective's own moment of the interval falls after {@code since} and up to {@code now}. The moments are
     * spread by id and compared with the stored time of the last computation, so a restart or a shard that moved to another
     * instance neither skips a pass nor runs every objective's pass in one tick.
     */
    static boolean passDue(int sloId, Duration interval, Instant since, Instant now) {
        if (since == null) {
            return true;
        }
        return now.isAfter(since) && slot(sloId, interval, now) > slot(sloId, interval, since);
    }

    private static long slot(int sloId, Duration interval, Instant at) {
        return Math.floorDiv(at.toEpochMilli() - offset(sloId, interval).toMillis(), interval.toMillis());
    }

    static Duration offset(int sloId, Duration interval) {
        long seconds = interval.toSeconds();
        return seconds == 0 ? Duration.ZERO : Duration.ofSeconds(sloId * 2_654_435_761L % seconds);
    }
}
