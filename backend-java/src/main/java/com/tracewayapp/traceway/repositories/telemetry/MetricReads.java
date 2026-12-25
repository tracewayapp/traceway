package com.tracewayapp.traceway.repositories.telemetry;

import com.tracewayapp.traceway.models.telemetry.DiscoveredMetric;
import com.tracewayapp.traceway.models.telemetry.TimePoint;
import com.tracewayapp.traceway.models.telemetry.search.Window;
import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/** The reads over metric_points. */
public interface MetricReads {
    String CPU_USAGE = "cpu.used_pcnt";
    String MEMORY_USAGE = "mem.used";
    String MEMORY_TOTAL = "mem.total";

    /** What a server last reported of a metric, with the tags of that sample. */
    record ServerSample(String serverName, double value, Instant reportedAt, Map<String, String> tags) {}

    enum Aggregation { AVERAGE, LARGEST, LAST }

    /**
     * One metric per bucket.
     *
     * @param tags    what the samples must carry
     * @param groupBy the tags whose values make a series
     */
    record Series(Window window, String metric, int intervalMinutes, Aggregation aggregation, Map<String, String> tags,
                  List<String> groupBy) {}

    /** 0 without samples. */
    double average(Window window, String metric);

    List<String> servers(Window window);

    /** Every server that reported the metric since a time, by name. */
    List<ServerSample> latestPerServer(UUID projectId, String metric, Instant since);

    /** The average per bucket and server; every server when none is named. */
    Map<String, List<TimePoint>> averagePerServer(Window window, String metric, int intervalMinutes, Collection<String> servers);

    /** The points by the values of the grouping tags; a sample without one of them is left out. */
    Map<List<String>, List<TimePoint>> series(Series series);

    /** How many buckets a series may have. */
    int MAX_BUCKETS = 2000;

    /**
     * What a chart asks for.
     *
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

    /**
     * @param byKey     the points by group; see {@link MetricGroups} for the keys
     * @param truncated whether there were more groups than asked for
     */
    record Groups(Map<String, List<TimePoint>> byKey, boolean truncated) {}

    Groups query(Query query);

    /** By name; without the type and unit, which the registry holds. */
    List<DiscoveredMetric> discover(Window window);

    List<String> tagValues(Window window, String metric, String tagKey);
}
