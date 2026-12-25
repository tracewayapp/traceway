package com.tracewayapp.traceway.dto.metrics;

import java.util.List;

/**
 * The answers of a widget's queries, in their order.
 *
 * @param intervalMinutes the width of a time bucket, which may be more than was asked for
 */
public record MetricQueryResponse(List<MetricQueryResult> results, int intervalMinutes) {
    public static final MetricQueryResponse EMPTY = new MetricQueryResponse(List.of(), 0);
}
