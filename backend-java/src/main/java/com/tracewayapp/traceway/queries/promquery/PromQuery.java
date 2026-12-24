package com.tracewayapp.traceway.queries.promquery;

import com.tracewayapp.traceway.queries.DeepStack;
import com.tracewayapp.traceway.queries.QueryError;
import com.tracewayapp.traceway.queries.promql.labels.Labels;
import com.tracewayapp.traceway.queries.promql.labels.Matcher;
import com.tracewayapp.traceway.queries.promql.parser.Expr;
import com.tracewayapp.traceway.queries.promql.parser.ParseException;
import com.tracewayapp.traceway.queries.promql.parser.PromqlParser;
import com.tracewayapp.traceway.queries.text.GoStrings;
import jakarta.inject.Inject;
import jakarta.inject.Singleton;
import java.time.Duration;
import java.util.List;

/**
 * Evaluates PromQL over Traceway's metrics. Point metrics are read as float series and distribution metrics as native
 * histograms; names match as stored or underscore-escaped.
 */
@Singleton
public final class PromQuery {
    public static final Duration TIMEOUT = Duration.ofSeconds(30);
    /** In bytes of UTF-8. Parsing time grows with the square of a query's nesting. */
    public static final int MAX_QUERY_LENGTH = 16 << 10;
    /** Prometheus' own bound on (end - start) / step. */
    public static final int MAX_POINTS_PER_SERIES = 11_000;
    /** The {@code match[]} selectors of one lookup. Each is a read of its own; Grafana sends one. */
    public static final int MAX_MATCH_SELECTORS = 100;

    private final MetricEngine metricEngine;

    @Inject
    PromQuery(MetricEngine metricEngine) {
        this.metricEngine = metricEngine;
    }

    /** Parses a query; throws {@link QueryError} of type bad_data. */
    public static Expr parse(String query) {
        requireLength("query", query);
        try {
            return DeepStack.call(query.length(), () -> PromqlParser.parse(query));
        } catch (ParseException e) {
            throw QueryError.badData(e.getMessage());
        }
    }

    /** The query broken over lines where it is long. */
    public static String format(String query) {
        Expr expr = parse(query);
        return DeepStack.call(query.length(), expr::pretty);
    }

    private static void requireLength(String what, String text) {
        int length = GoStrings.utf8Length(text);
        if (length > MAX_QUERY_LENGTH) {
            throw QueryError.badData("the " + what + " is " + length + " bytes long; a " + what + " may be at most " + MAX_QUERY_LENGTH);
        }
    }

    /** Parses a dashboard query the way it is checked before it is saved. */
    public static Expr parseDashboard(String query) {
        return parseDashboard(query, Duration.ofMinutes(1), Duration.ofHours(1));
    }

    /**
     * Parses a dashboard query with {@code $__interval}, {@code $__rate_interval} and {@code $__range} expanded. The length
     * limit applies to the query as written, as an expansion adds no nesting.
     */
    public static Expr parseDashboard(String query, Duration interval, Duration range) {
        requireLength("query", query);
        String expanded = expandVariables(query, interval, range);
        return DeepStack.call(expanded.length(), () -> {
            Expr expr;
            try {
                expr = PromqlParser.parse(expanded);
            } catch (ParseException e) {
                String reference = DashboardVariables.leftover(expanded);
                throw reference == null ? QueryError.badData(e.getMessage()) : DashboardVariables.unknown(reference);
            }
            DashboardVariables.requireNone(expr);
            return expr;
        });
    }

    /** Replaces the dashboard variables and leaves any other reference as written. */
    public static String expandVariables(String query, Duration interval, Duration range) {
        return DashboardVariables.expand(query, interval, range);
    }

    public PromResult run(PromRequest request) {
        return metricEngine.run(request);
    }

    /** Parses one {@code match[]} selector; throws {@link QueryError} of type bad_data. */
    public static List<Matcher> parseSelector(String selector) {
        requireLength("selector", selector);
        try {
            return PromqlParser.parseSelector(selector);
        } catch (ParseException e) {
            throw QueryError.badData(e.getMessage());
        }
    }

    public MetricLookup.Answer<Labels> series(MetricLookup lookup) {
        return metricEngine.series(lookup);
    }

    public MetricLookup.Answer<String> labelNames(MetricLookup lookup) {
        return metricEngine.labelNames(lookup);
    }

    public MetricLookup.Answer<String> labelValues(MetricLookup lookup, String name) {
        return metricEngine.labelValues(lookup, name);
    }
}
