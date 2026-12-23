package com.tracewayapp.traceway.queries.tracequery;

import java.util.List;

/**
 * The function that turns the selected spans into time series.
 *
 * @param attribute what the function measures, null when it counts spans
 * @param comparison of compare(), else null
 */
record SpanMetric(MetricFunction function, Attribute attribute, List<Double> quantiles, List<Attribute> groupBy, Comparison comparison) {
    static final int DEFAULT_COMPARED_VALUES = 10;

    /**
     * compare() splits the spans into those a filter selects, within a window if it has one, and the others.
     *
     * @param topValues how many values of each attribute are kept
     */
    record Comparison(SpansetExpr.Filter selection, int topValues, Window window) {}

    /** Open at the start and closed at the end, in nanoseconds since 1970. */
    record Window(long start, long end) {
        boolean contains(long time) {
            return time > start && time <= end;
        }
    }
}
