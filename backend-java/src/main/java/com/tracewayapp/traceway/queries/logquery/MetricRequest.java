package com.tracewayapp.traceway.queries.logquery;

import com.tracewayapp.traceway.queries.promql.engine.Interruption;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.UUID;

/**
 * A LogQL metric query over a project's logs.
 *
 * @param text the query as written, for the positions of warnings
 * @param step the interval of a range query, null for an instant query at {@code end}
 * @param tagFilters added to every stream selector, matched on the attribute's exact key
 */
public record MetricRequest(
    UUID projectId, MetricQuery query, String text, Instant start, Instant end, Duration step,
    Map<String, String> tagFilters, Interruption interruption
) {}
