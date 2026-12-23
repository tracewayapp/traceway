package com.tracewayapp.traceway.queries.promquery;

import com.tracewayapp.traceway.queries.promql.engine.Interruption;
import com.tracewayapp.traceway.queries.promql.parser.Expr;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * A PromQL query over a project's metrics.
 *
 * @param query the text; with {@code expr} set it only places the positions of warnings
 * @param expr the parsed query, or null to parse the text. Running it changes it
 * @param step the interval of a range query, null for an instant query at {@code end}
 * @param tagFilters added to every selector as equality matchers
 * @param counters the metrics registered as monotonic counters
 * @param requireDistinctCounters refuses counters that merge into one label set, whose total depends on where the read
 *     starts; for values that are stored
 * @param lookback replaces the five minutes an instant selector looks back, or null
 * @param interruption the caller's deadline; a query never runs longer than 30 seconds
 */
public record PromRequest(
    UUID projectId, String query, Expr expr, Instant start, Instant end, Duration step,
    Map<String, String> tagFilters, Set<String> counters, boolean requireDistinctCounters, Duration lookback,
    Interruption interruption
) {}
