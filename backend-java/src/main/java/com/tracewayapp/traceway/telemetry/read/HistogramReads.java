package com.tracewayapp.traceway.telemetry.read;

import com.tracewayapp.traceway.db.Repositories;
import com.tracewayapp.traceway.telemetry.histogram.HistogramSeries;
import com.tracewayapp.traceway.telemetry.model.MetricExemplar;
import java.util.List;
import java.util.Map;
import java.util.function.Function;

/** The reads over metric_histograms and metric_exemplars. */
public interface HistogramReads {
    static HistogramReads get() {
        return Repositories.get(HistogramReads.class);
    }

    /**
     * One merged histogram per group per interval.
     *
     * @param tagFilters an empty value matches rows without the tag
     * @param group the name of the group a row's dimensions belong to, null to leave the row out before the busiest groups
     *     are chosen; asked once for each distinct set of dimensions
     * @param maxGroups 0 for no limit
     */
    HistogramSeries.Result query(Window window, String name, int intervalMinutes, Map<String, String> tagFilters,
                                 Function<Map<String, String>, String> group, int maxGroups);

    /** Grouped and named the way the series of point metrics are. */
    default HistogramSeries.Result query(Window window, String name, int intervalMinutes, Map<String, String> tagFilters,
                                         List<String> groupBy, int maxGroups) {
        return query(window, name, intervalMinutes, tagFilters, dims -> MetricGroups.key(dims, groupBy), maxGroups);
    }

    /** By name, with sorted dimension keys and the type "histogram". */
    List<DiscoveredMetric> discover(Window window);

    List<String> tagValues(Window window, String metricName, String tagKey);

    /** The worst values in the range, largest first; at most 50. */
    List<MetricExemplar> exemplars(Window window, String metricName, Map<String, String> tagFilters, int limit);
}
