package com.tracewayapp.traceway.telemetry.read;

import com.tracewayapp.traceway.db.Repositories;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/** The reads over metric_points. */
public interface MetricReads {
    static MetricReads get() {
        return Repositories.get(MetricReads.class);
    }

    /** How many buckets a series may have. */
    int MAX_BUCKETS = 2000;

    /**
     * @param aggregation avg (also for anything unknown), min, max, sum, count, last, or rate: the per-second increase of
     *     every series, added up
     * @param maxGroups 0 for no limit
     */
    record Query(Window window, String name, int intervalMinutes, String aggregation, Map<String, String> tagFilters,
                 List<String> groupBy, int maxGroups) {
        public Query withAggregation(String other) {
            return new Query(window, name, intervalMinutes, other, tagFilters, groupBy, maxGroups);
        }
    }

    /** @param truncated whether there were more groups than asked for */
    record Series(Map<String, List<TimePoint>> groups, boolean truncated) {}

    record LatestPoint(String serverName, double value, Instant lastReportedAt, Map<String, String> tags) {}

    Series query(Query query);

    /** By name; without the type and unit, which the registry holds. */
    List<DiscoveredMetric> discover(Window window);

    List<String> tagValues(Window window, String metricName, String tagKey);

    /** The distinct {@code server_name} values. */
    List<String> servers(Window window);

    /** 0 without points. */
    double average(Window window, String metricName);

    /** One series per server; an empty list of servers stands for all of them. */
    Map<String, List<TimePoint>> averagePerServer(Window window, String metricName, int intervalMinutes, List<String> servers);

    List<LatestPoint> latestPerServer(UUID projectId, String metricName, Instant since);
}
