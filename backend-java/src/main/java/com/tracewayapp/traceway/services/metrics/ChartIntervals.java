package com.tracewayapp.traceway.services.metrics;

import java.time.Duration;

/** How wide the time buckets of a chart are. */
public final class ChartIntervals {
    private ChartIntervals() {}

    /** The bucket in minutes a dashboard uses for a range of this length. */
    public static int minutesFor(Duration range) {
        if (range.compareTo(Duration.ofHours(2)) < 0) {
            return 1;
        }
        if (range.compareTo(Duration.ofHours(12)) < 0) {
            return 5;
        }
        if (range.compareTo(Duration.ofHours(48)) < 0) {
            return 15;
        }
        return range.compareTo(Duration.ofDays(7)) < 0 ? 60 : 240;
    }

    /** The smallest bucket in minutes that keeps a series of this range within {@code maxBuckets} points. */
    public static int smallest(Duration range, int maxBuckets) {
        long perMinute = 60L * (Math.max(2, maxBuckets) - 1);
        return (int) Math.max(1, (range.toSeconds() + perMinute - 1) / perMinute);
    }
}
