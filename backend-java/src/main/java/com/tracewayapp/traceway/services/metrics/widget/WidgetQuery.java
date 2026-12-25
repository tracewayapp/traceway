package com.tracewayapp.traceway.services.metrics.widget;

import com.tracewayapp.traceway.query.promql.engine.Interruption;
import java.time.Instant;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * A widget source that holds a query, and the range it is asked for.
 *
 * @param tagFilters the instance filter of a dashboard and the signed filters of a shared one, added to every selector
 * @param counters the metrics registered as counters; only PromQL uses it
 * @param instant a TraceQL source that wants one sample even in a widget of charts
 * @param wholeRange one value per series over the whole range instead of a time series
 * @param hideQueryText names the series by the labels that differ between them, for viewers who must not see the query
 * @param interruption the deadline of the request
 */
public record WidgetQuery(
    UUID projectId, String query, Map<String, String> tagFilters, Set<String> counters,
    Instant from, Instant to, int intervalMinutes, boolean instant, boolean wholeRange, boolean hideQueryText,
    Interruption interruption
) {}
