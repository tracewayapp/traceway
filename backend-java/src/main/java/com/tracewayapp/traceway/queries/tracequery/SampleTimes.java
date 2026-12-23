package com.tracewayapp.traceway.queries.tracequery;

import com.tracewayapp.traceway.queries.QueryError;
import com.tracewayapp.traceway.telemetry.store.SpanTimes;
import java.time.Duration;
import java.time.Instant;

/**
 * When a metrics query has samples and which spans each one covers.
 *
 * @param after spans that start at this time or earlier are not covered
 * @param step zero for an instant query, whose one sample covers everything
 */
record SampleTimes(Instant start, Instant end, Instant after, Duration step, int count) {
    private static final int MAX_POINTS = 11_000;

    static SampleTimes of(Instant start, Instant end, Duration step) {
        if (step == null || step.isZero()) {
            return new SampleTimes(start, end, start, Duration.ZERO, 1);
        }
        long steps = Duration.between(start, end).dividedBy(step);
        if (steps >= MAX_POINTS) {
            throw QueryError.badData("exceeded maximum resolution of " + MAX_POINTS + " points per series; increase the step");
        }
        return new SampleTimes(start, end, start.minus(step), step, (int) steps + 1);
    }

    boolean isInstant() {
        return step.isZero();
    }

    Instant time(int point) {
        return isInstant() ? end : start.plus(step.multipliedBy(point));
    }

    /** What a rate is divided by. */
    double seconds() {
        Duration covered = isInstant() ? Duration.between(start, end) : step;
        return covered.getSeconds() + covered.getNano() / 1e9;
    }

    /** The sample that covers a time in nanoseconds since 1970, -1 for none. A sample covers the step up to its own time. */
    int covering(long nanos) {
        long first = SpanTimes.toNanos(after);
        if (nanos <= first || nanos > SpanTimes.toNanos(end)) {
            return -1;
        }
        long point = isInstant() ? 0 : (nanos - first - 1) / step.toNanos();
        return point < count ? (int) point : -1;
    }
}
