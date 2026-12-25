package com.tracewayapp.traceway.dto.metrics;

import java.util.List;
import java.util.Map;
import org.jspecify.annotations.Nullable;

/**
 * One series of a widget, or one per value of a tag. A stored widget keeps its sources in the same form.
 *
 * @param type a query source evaluates {@code query}; any other reads the metric {@code name}
 * @param instant a TraceQL source can request one sample even in a mixed panel
 * @param threshold the "good" limit of {@code good_ratio}; a rated catalog metric has a default
 */
public record MetricQueryItem(String type, boolean instant, String query, String name, String aggregation,
        @Nullable Map<String, String> tagFilters, String groupBy, @Nullable Double threshold) {
    public static final MetricQueryItem EMPTY = new MetricQueryItem("", false, "", "", "", null, "", null);

    public MetricQueryItem withTagFilters(Map<String, String> filters) {
        return new MetricQueryItem(type, instant, query, name, aggregation, filters, groupBy, threshold);
    }

    public MetricQueryItem withAggregation(String other) {
        return new MetricQueryItem(type, instant, query, name, other, tagFilters, groupBy, threshold);
    }

    public Map<String, String> filters() {
        return tagFilters == null ? Map.of() : tagFilters;
    }

    public List<String> groups() {
        return groupBy.isEmpty() ? List.of() : List.of(groupBy);
    }
}
