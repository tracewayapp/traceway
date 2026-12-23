package com.tracewayapp.traceway.queries.tracequery;

import java.util.Map;

/**
 * A parsed TraceQL query. {@link TraceQuery#parse} makes one.
 *
 * @param metric null for a query that only searches traces
 * @param ranking the topk or bottomk after the metric, or null
 * @param tagFilters what every span must have to be read at all
 */
public record TraceqlQuery(Pipeline pipeline, SpanMetric metric, Ranking ranking, Map<String, String> tagFilters) {
    record Ranking(boolean isTop, int count) {}

    public boolean isMetric() {
        return metric != null;
    }

    /**
     * Limits the spans before traces are put together, so that the attributes of a trace and the relations within it stay
     * inside the filters of a dashboard as well.
     */
    public TraceqlQuery withTagFilters(Map<String, String> filters) {
        return filters.isEmpty() ? this : new TraceqlQuery(pipeline, metric, ranking, Map.copyOf(filters));
    }
}
