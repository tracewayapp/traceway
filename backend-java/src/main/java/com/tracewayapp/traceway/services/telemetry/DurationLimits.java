package com.tracewayapp.traceway.services.telemetry;

import com.tracewayapp.traceway.error.ApiException;

/** Between which durations a search looks, in nanoseconds; 0 is no limit. */
public record DurationLimits(long min, long max) {
    private static final double NANOS_PER_MILLI = 1_000_000;
    private static final double MAX_MILLIS = Long.MAX_VALUE / NANOS_PER_MILLI;

    public static DurationLimits ofMillis(double min, double max) {
        if (!(min >= 0 && max >= 0 && min < MAX_MILLIS && max < MAX_MILLIS)) {
            throw ApiException.invalid("Duration limits must be non-negative and fit within 292 years.");
        }
        if (max > 0 && min > max) {
            throw ApiException.invalid("The maximum duration must be at least the minimum duration.");
        }
        return new DurationLimits((long) (min * NANOS_PER_MILLI), (long) (max * NANOS_PER_MILLI));
    }
}
