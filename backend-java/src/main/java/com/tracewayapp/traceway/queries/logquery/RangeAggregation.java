package com.tracewayapp.traceway.queries.logquery;

import java.util.Map;

/**
 * A range aggregation such as {@code count_over_time({...}[5m])}.
 *
 * @param parameter the quantile of quantile_over_time
 * @param range in nanoseconds, like {@code offset}
 * @param grouping its own clause, null without one
 */
record RangeAggregation(String function, double parameter, LogExpr expr, long range, long offset, Grouping grouping) {
    enum Value {
        /** Counts lines or bytes and forbids unwrap. */
        LINES,
        /** Needs an unwrapped number. */
        NUMBER,
        EITHER
    }

    static final Map<String, Value> FUNCTIONS = Map.ofEntries(
        Map.entry("count_over_time", Value.LINES), Map.entry("bytes_over_time", Value.LINES), Map.entry("bytes_rate", Value.LINES),
        Map.entry("absent_over_time", Value.EITHER), Map.entry("rate", Value.EITHER), Map.entry("rate_counter", Value.NUMBER),
        Map.entry("sum_over_time", Value.NUMBER), Map.entry("avg_over_time", Value.NUMBER), Map.entry("min_over_time", Value.NUMBER),
        Map.entry("max_over_time", Value.NUMBER), Map.entry("stdvar_over_time", Value.NUMBER),
        Map.entry("stddev_over_time", Value.NUMBER), Map.entry("quantile_over_time", Value.NUMBER),
        Map.entry("first_over_time", Value.NUMBER), Map.entry("last_over_time", Value.NUMBER));

    boolean countsBytes() {
        return function.equals("bytes_over_time") || function.equals("bytes_rate");
    }

    /** Whether it only counts lines or their bytes. */
    boolean isCount() {
        return countsBytes() || function.equals("count_over_time") || function.equals("rate");
    }

    boolean isAbsence() {
        return function.equals("absent_over_time");
    }

    /** Whether aggregating a group of series is aggregating their sum, so that only a sum's labels need telling apart. */
    boolean isAdditive() {
        return isCount() || function.equals("sum_over_time");
    }
}
