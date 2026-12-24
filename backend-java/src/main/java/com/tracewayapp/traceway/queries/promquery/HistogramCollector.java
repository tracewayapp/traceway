package com.tracewayapp.traceway.queries.promquery;

import com.tracewayapp.traceway.json.GoJson;
import com.tracewayapp.traceway.queries.text.GoStrings;
import com.tracewayapp.traceway.telemetry.histogram.Histogram;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * Merges histogram rows into one histogram per group and interval. Rows may come in any order and any number per cell.
 * With more groups than asked for the ones with the most observations stay; groups are collected up to a multiple of that
 * number first, and past it further groups are not looked at.
 */
public final class HistogramCollector {
    private final long intervalSeconds;
    private final List<String> groupBy;
    private final int maxGroups;
    private final Map<List<String>, Group> groups = new HashMap<>();
    private boolean truncated;

    private static final class Group {
        final List<String> values;
        final TreeMap<Long, Cell> cells = new TreeMap<>();
        double count;

        Group(List<String> values) {
            this.values = values;
        }

        /** The values as one text, which orders the groups. */
        String identity() {
            return GoJson.encodeString(values);
        }
    }

    private static final class Cell {
        final Histogram histogram = new Histogram();
        int grainSeconds;
    }

    public HistogramCollector(int intervalMinutes, List<String> groupBy, int maxGroups) {
        this.intervalSeconds = Math.max(intervalMinutes, 1) * 60L;
        this.groupBy = groupBy;
        this.maxGroups = maxGroups;
    }

    /** @param values the row's values of the tags it is grouped by */
    public void add(long epochSeconds, List<String> values, Histogram histogram, int grainSeconds) {
        Group group = groups.get(values);
        if (group == null) {
            if (maxGroups > 0 && groups.size() >= Math.max(2 * maxGroups, maxGroups + 2000)) {
                truncated = true;
                return;
            }
            group = new Group(values);
            groups.put(values, group);
        }
        Cell cell = group.cells.computeIfAbsent(epochSeconds / intervalSeconds * intervalSeconds, t -> new Cell());
        cell.histogram.merge(histogram);
        cell.grainSeconds = Math.max(cell.grainSeconds, grainSeconds);
        group.count += histogram.count();
    }

    public HistogramGroups result() {
        Map<String, Group> byIdentity = new LinkedHashMap<>();
        groups.values().stream().map(g -> Map.entry(g.identity(), g))
            .sorted((a, b) -> GoStrings.compare(a.getKey(), b.getKey()))
            .forEach(e -> byIdentity.put(e.getKey(), e.getValue()));
        List<Group> kept = new ArrayList<>(byIdentity.values());
        if (maxGroups > 0 && kept.size() > maxGroups) {
            List<Group> busiest = new ArrayList<>(kept);
            busiest.sort((a, b) -> Double.compare(b.count, a.count));
            kept.retainAll(java.util.Set.copyOf(busiest.subList(0, maxGroups)));
            truncated = true;
        }
        return new HistogramGroups(kept.stream().map(this::group).toList(), truncated);
    }

    private HistogramGroups.Group group(Group group) {
        Map<String, String> tags = new HashMap<>();
        for (int i = 0; i < groupBy.size(); i++) {
            tags.put(groupBy.get(i), group.values.get(i));
        }
        List<HistogramGroups.Point> points = new ArrayList<>(group.cells.size());
        group.cells.forEach((time, cell) -> points.add(new HistogramGroups.Point(time, cell.histogram, cell.grainSeconds)));
        return new HistogramGroups.Group(tags, points);
    }
}
