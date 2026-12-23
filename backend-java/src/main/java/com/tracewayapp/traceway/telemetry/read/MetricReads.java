package com.tracewayapp.traceway.telemetry.read;

import com.tracewayapp.traceway.db.Repositories;
import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/** The reads over metric_points behind the home page and the server overview. */
public interface MetricReads {
    static MetricReads get() {
        return Repositories.get(MetricReads.class);
    }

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
}
