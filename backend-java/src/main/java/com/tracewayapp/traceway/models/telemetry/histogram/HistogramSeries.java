package com.tracewayapp.traceway.models.telemetry.histogram;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * Merges histogram rows into one histogram per group and time bucket, in any order and any number of rows per cell.
 *
 * <p>With more groups than {@code maxGroups} the ones with the most observations are kept, so a breakdown shows its busiest
 * rows. Groups are collected up to a multiple of the cap first; past that, further groups are not looked at.
 */
public final class HistogramSeries {
    /** @param truncated whether there were more groups than asked for */
    public record Result(Map<String, List<HistogramPoint>> groups, boolean truncated) {}

    private static final class Bucket {
        final Histogram histogram = new Histogram();
        int grainSeconds;
    }

    private static final class Group {
        final TreeMap<Long, Bucket> buckets = new TreeMap<>();
        double count;
    }

    private final long intervalSeconds;
    private final int maxGroups;
    private final Map<String, Group> groups = new HashMap<>();
    private boolean truncated;

    /** @param maxGroups 0 for no limit */
    public HistogramSeries(int intervalMinutes, int maxGroups) {
        this.intervalSeconds = 60L * Math.max(1, intervalMinutes);
        this.maxGroups = maxGroups;
    }

    public void add(Instant recordedAt, String key, Histogram histogram, int grainSeconds) {
        Group group = groups.get(key);
        if (group == null) {
            if (maxGroups > 0 && groups.size() >= Math.max(2 * maxGroups, maxGroups + 2000)) {
                truncated = true;
                return;
            }
            groups.put(key, group = new Group());
        }
        long start = recordedAt.getEpochSecond() / intervalSeconds * intervalSeconds;
        Bucket bucket = group.buckets.computeIfAbsent(start, s -> new Bucket());
        bucket.histogram.merge(histogram);
        bucket.grainSeconds = Math.max(bucket.grainSeconds, grainSeconds);
        group.count += histogram.count();
    }

    public Result result() {
        List<Map.Entry<String, Group>> kept = new ArrayList<>(groups.entrySet());
        boolean over = maxGroups > 0 && kept.size() > maxGroups;
        if (over) {
            kept.sort(Comparator.comparingDouble((Map.Entry<String, Group> e) -> -e.getValue().count)
                    .thenComparing(Map.Entry::getKey));
            kept = kept.subList(0, maxGroups);
        }
        Map<String, List<HistogramPoint>> series = new TreeMap<>();
        for (Map.Entry<String, Group> entry : kept) {
            List<HistogramPoint> points = new ArrayList<>();
            entry.getValue().buckets.forEach((start, bucket) -> points.add(
                    new HistogramPoint(Instant.ofEpochSecond(start), bucket.histogram, bucket.grainSeconds)));
            series.put(entry.getKey(), points);
        }
        return new Result(series, truncated || over);
    }
}
