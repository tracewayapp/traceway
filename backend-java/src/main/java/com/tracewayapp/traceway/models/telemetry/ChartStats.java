package com.tracewayapp.traceway.models.telemetry;

/**
 * The values charted in one bucket.
 *
 * @param bucket   the start in Unix seconds, 0 for a whole range
 * @param present  the rows that carry the value
 * @param numeric  those where it is a number
 * @param integral those whose number is whole
 */
public record ChartStats(long bucket, long present, long numeric, long integral, double sum, double min, double max, double p50,
                         double p95, double p99) {
    /**
     * Keeps every statistic inside what JSON can carry: each charted value is finite, but a sum of them, or a percentile
     * between two of them, can still overflow.
     */
    public ChartStats finite() {
        return new ChartStats(bucket, present, numeric, integral, finite(sum), finite(min), finite(max), finite(p50), finite(p95),
                finite(p99));
    }

    private static double finite(double value) {
        if (Double.isNaN(value)) {
            return 0;
        }
        return Math.clamp(value, -Double.MAX_VALUE, Double.MAX_VALUE);
    }

    public ChartStats withPercentiles(double median, double ninetyFifth, double ninetyNinth) {
        return new ChartStats(bucket, present, numeric, integral, sum, min, max, median, ninetyFifth, ninetyNinth);
    }
}
