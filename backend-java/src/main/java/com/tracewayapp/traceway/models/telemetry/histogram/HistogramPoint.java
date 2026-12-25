package com.tracewayapp.traceway.models.telemetry.histogram;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.TreeMap;

/**
 * The merged observations of one time bucket.
 *
 * @param grainSeconds the coarsest stored row merged into it: 60, 3600 or 86400. A point of a grain longer than the bucket
 *     holds everything of that longer period, see {@link #spread}
 */
public record HistogramPoint(Instant timestamp, Histogram histogram, int grainSeconds) {
    /**
     * Makes a chart of points whose stored grain is longer than the chart's bucket. An hour row lands in the :00 bucket of
     * a 15 minute chart, which would draw four times the count there and nothing in the next three, so it is divided evenly
     * over the buckets its hour covers, inside the range. Percentiles do not change; counts, sums and rates come out per
     * bucket.
     *
     * <p>For charts only: anything that counts events (SLOs, alert thresholds) reads the points as stored.
     */
    public static List<HistogramPoint> spread(List<HistogramPoint> points, int intervalMinutes, Instant from, Instant to) {
        long interval = intervalMinutes * 60L;
        if (interval <= 0 || points.stream().allMatch(p -> p.grainSeconds <= interval)) {
            return points;
        }
        TreeMap<Long, Histogram> merged = new TreeMap<>();
        long first = from.getEpochSecond() / interval * interval;
        for (HistogramPoint point : points) {
            long start = point.timestamp.getEpochSecond();
            List<Long> covered = new ArrayList<>();
            for (long bucket = start; point.grainSeconds > interval && bucket < start + point.grainSeconds; bucket += interval) {
                if (bucket >= first && bucket <= to.getEpochSecond()) {
                    covered.add(bucket);
                }
            }
            if (covered.isEmpty()) {
                covered.add(start);
            }
            Histogram share = covered.size() == 1 ? point.histogram : point.histogram.scaled(1.0 / covered.size());
            covered.forEach(bucket -> merged.computeIfAbsent(bucket, b -> new Histogram()).merge(share));
        }
        List<HistogramPoint> out = new ArrayList<>(merged.size());
        merged.forEach((bucket, histogram) -> out.add(new HistogramPoint(Instant.ofEpochSecond(bucket), histogram, 0)));
        return out;
    }
}
