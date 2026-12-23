package com.tracewayapp.traceway.queries.promquery;

import com.tracewayapp.traceway.queries.promql.parser.Expr;
import java.time.Duration;

/** Evaluates PromQL over Traceway's metrics. */
public final class PromQuery {
    public static final Duration TIMEOUT = Duration.ofSeconds(30);
    /** In bytes of UTF-8. Parsing time grows with the square of a query's nesting. */
    public static final int MAX_QUERY_LENGTH = 16 << 10;

    private PromQuery() {}

    /** Parses a query; throws {@link com.tracewayapp.traceway.queries.QueryError} of type bad_data. */
    public static Expr parse(String query) {
        throw new UnsupportedOperationException("not ported yet");
    }

    /** Parses a dashboard query with {@code $__interval}, {@code $__rate_interval} and {@code $__range} expanded. */
    public static Expr parseDashboard(String query, Duration interval, Duration range) {
        throw new UnsupportedOperationException("not ported yet");
    }

    /** Replaces the dashboard variables and leaves any other reference as written. */
    public static String expandVariables(String query, Duration interval, Duration range) {
        throw new UnsupportedOperationException("not ported yet");
    }

    public static PromResult run(PromRequest request) {
        throw new UnsupportedOperationException("not ported yet");
    }
}
