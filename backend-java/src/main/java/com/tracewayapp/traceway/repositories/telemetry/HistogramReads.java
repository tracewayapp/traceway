package com.tracewayapp.traceway.repositories.telemetry;

import com.tracewayapp.traceway.models.telemetry.DiscoveredMetric;
import com.tracewayapp.traceway.models.telemetry.MetricExemplar;
import com.tracewayapp.traceway.models.telemetry.histogram.HistogramSeries;
import com.tracewayapp.traceway.models.telemetry.search.Window;
import java.util.List;
import java.util.Map;

/** The reads over metric_histograms and metric_exemplars. */
public interface HistogramReads {
    /**
     * One merged histogram per group per interval. The groups are named the way the series of point metrics are.
     *
     * @param tagFilters an empty value matches rows without the tag
     * @param maxGroups 0 for no limit
     */
    HistogramSeries.Result query(Window window, String name, int intervalMinutes, Map<String, String> tagFilters,
                                 List<String> groupBy, int maxGroups);

    /** By name, with sorted dimension keys and the type "histogram". */
    List<DiscoveredMetric> discover(Window window);

    List<String> tagValues(Window window, String metricName, String tagKey);

    /** The worst values in the range, largest first; at most 50. */
    List<MetricExemplar> exemplars(Window window, String metricName, Map<String, String> tagFilters, int limit);
}
