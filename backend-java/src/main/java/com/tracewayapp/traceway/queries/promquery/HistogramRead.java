package com.tracewayapp.traceway.queries.promquery;

import com.tracewayapp.traceway.queries.promql.labels.Matcher;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.function.Predicate;

/**
 * Asks for one histogram per group and interval of a distribution metric. A group is identified by its exact values of
 * the {@code groupBy} tags.
 *
 * @param matchers keep the rows whose tags match all of them; the name of a matcher is a tag key as stored, and a missing
 *     tag has the empty value
 * @param keep decides which groups stay from all tags of a group
 * @param maxGroups of the groups left by both, the busiest are returned
 */
public record HistogramRead(
    String name, Instant from, Instant to, int intervalMinutes, List<String> groupBy, List<Matcher> matchers,
    Predicate<Map<String, String>> keep, int maxGroups
) {}
