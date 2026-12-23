package com.tracewayapp.traceway.queries.promql.engine;

import java.util.List;

/**
 * What the query does with the series it selects, so that storage can read no more than that. Times and durations are
 * in milliseconds.
 *
 * @param step the resolution of the query, or of the innermost subquery around the selector
 * @param function the function or aggregation applied to the selector, empty for none
 * @param grouping the labels an aggregation right around the selector groups by
 * @param by whether it groups by them or by all others
 * @param range the range of a range selector, 0 for an instant one
 */
public record SelectHints(long start, long end, long step, String function, List<String> grouping, boolean by, long range) {}
