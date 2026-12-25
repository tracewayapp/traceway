package com.tracewayapp.traceway.query.promquery;

import com.tracewayapp.traceway.models.telemetry.histogram.Histogram;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/** @param truncated whether there were more groups than asked for */
public record HistogramGroups(List<Group> groups, boolean truncated) {
    /** @param tags the group's value of every tag it was grouped by, empty ones included */
    public record Group(Map<String, String> tags, List<Point> points) {}

    /**
     * What one interval holds.
     *
     * @param time the start of the interval in Unix seconds
     * @param grainSeconds the coarsest stored row merged into the point (60, 3600 or 86400). A point of a grain longer than
     *     the interval holds everything of that longer period
     */
    public record Point(long time, Histogram histogram, int grainSeconds) {}

    /**
     * Divides points whose grain is longer than the interval evenly over the intervals their period covers inside the
     * range, so that an hour row does not show as four times the count in one quarter and nothing in the next three.
     * Percentiles stay as they are; counts and sums come out per interval.
     */
    static List<Point> spread(List<Point> points, int intervalMinutes, long from, long to) {
        long interval = intervalMinutes * 60L;
        if (points.stream().allMatch(p -> p.grainSeconds() <= interval)) {
            return points;
        }
        TreeMap<Long, Histogram> merged = new TreeMap<>();
        long first = from / interval * interval;
        for (Point point : points) {
            List<Long> buckets = new ArrayList<>();
            if (point.grainSeconds() > interval) {
                for (long bucket = point.time(); bucket < point.time() + point.grainSeconds(); bucket += interval) {
                    if (bucket >= first && bucket <= to) {
                        buckets.add(bucket);
                    }
                }
            }
            if (buckets.isEmpty()) {
                buckets.add(point.time());
            }
            Histogram share = buckets.size() == 1 ? point.histogram() : point.histogram().scaled(1.0 / buckets.size());
            for (long bucket : buckets) {
                merged.computeIfAbsent(bucket, b -> new Histogram()).merge(share);
            }
        }
        List<Point> out = new ArrayList<>(merged.size());
        merged.forEach((bucket, histogram) -> out.add(new Point(bucket, histogram, 0)));
        return out;
    }
}
