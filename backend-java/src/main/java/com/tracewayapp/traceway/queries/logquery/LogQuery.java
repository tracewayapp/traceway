package com.tracewayapp.traceway.queries.logquery;

import com.tracewayapp.traceway.queries.DeepStack;
import com.tracewayapp.traceway.queries.QueryError;
import com.tracewayapp.traceway.queries.promql.labels.Labels;
import com.tracewayapp.traceway.queries.promql.labels.Matcher;
import com.tracewayapp.traceway.queries.promquery.DashboardVariables;
import com.tracewayapp.traceway.queries.promquery.PromResult;
import com.tracewayapp.traceway.queries.text.GoStrings;
import java.time.Duration;
import java.util.List;
import java.util.regex.Pattern;

/**
 * Evaluates LogQL, the query language of Grafana Loki, over Traceway's logs. A log query is run here; a metric query has
 * its range aggregations evaluated over the logs and everything around them, which is PromQL, by the PromQL engine.
 */
public final class LogQuery {
    public static final Duration TIMEOUT = Duration.ofSeconds(30);
    /** In bytes of UTF-8. */
    public static final int MAX_QUERY_LENGTH = 16 << 10;
    /** The longest range of a query, 721 hours, as Loki's default. */
    public static final Duration MAX_RANGE = Duration.ofHours(721);
    /** Loki's bound on (end - start) / step. */
    public static final int MAX_POINTS_PER_SERIES = 11_000;
    public static final int DEFAULT_LIMIT = 100;
    public static final int MAX_LIMIT = 5000;
    /** The {@code match[]} selectors of one lookup. */
    public static final int MAX_SELECTORS = 16;

    /** Grafana's Loki data source sets it to the interval. The name ends at a word boundary. */
    private static final Pattern AUTO = Pattern.compile("\\$(?:__auto\\b|\\{__auto})");

    private LogQuery() {}

    /** Throws {@link QueryError} of type bad_data. */
    public static LogqlQuery parse(String query) {
        int length = GoStrings.utf8Length(query);
        if (length > MAX_QUERY_LENGTH) {
            throw QueryError.badData("the query is " + length + " bytes long; a query may be at most " + MAX_QUERY_LENGTH);
        }
        return parse(query, false);
    }

    /** Parses a stream selector alone. An empty text selects every stream. Throws {@link QueryError} of type bad_data. */
    public static List<Matcher> parseSelector(String selector) {
        if (com.tracewayapp.traceway.util.GoStrings.trimSpace(selector).isEmpty()) {
            return List.of();
        }
        LogExpr expr = switch (parse(selector)) {
            case LoggedLines(var lines) -> lines;
            case MetricQuery _ -> throw QueryError.badData("expected a stream selector without a pipeline");
        };
        if (!expr.stages().isEmpty()) {
            throw QueryError.badData("expected a stream selector without a pipeline");
        }
        return expr.matchers();
    }

    private static LogqlQuery parse(String query, boolean dashboard) {
        return DeepStack.call(query.length(), () -> {
            try {
                List<LogToken> tokens = LogLexer.lex(query);
                int first = 0;
                while (tokens.get(first).is("(")) {
                    first++;
                }
                return tokens.get(first).is("{") ? new LoggedLines(LogqlParser.parseLog(query, tokens))
                    : MetricQuery.parse(query, tokens, dashboard);
            } catch (LogParseException e) {
                throw QueryError.badData(e.getMessage());
            }
        });
    }

    /** Parses a metric query of a dashboard; throws {@link QueryError} of type bad_data. */
    public static MetricQuery parseDashboard(String query, Duration interval, Duration range) {
        if (GoStrings.utf8Length(query) > MAX_QUERY_LENGTH) {
            throw QueryError.badData("the query is too long");
        }
        String expanded = expandVariables(query, interval, range);
        LogqlQuery parsed;
        try {
            int length = GoStrings.utf8Length(expanded);
            if (length > MAX_QUERY_LENGTH) {
                throw QueryError.badData("the query is " + length + " bytes long; a query may be at most " + MAX_QUERY_LENGTH);
            }
            parsed = parse(expanded, true);
        } catch (QueryError e) {
            throw e.getMessage().contains("variable the client should have replaced") ? QueryError.badData("a dashboard query can use"
                + " $__interval, $__auto, $__rate_interval and $__range, and no other variable") : e;
        }
        return switch (parsed) {
            case MetricQuery metric -> metric;
            case LoggedLines _ -> throw QueryError.badData("a widget charts numbers, so its query must be a metric query, such as"
                + " sum(count_over_time({service_name=\"api\"}[$__auto]))");
        };
    }

    /** Replaces the dashboard variables, PromQL's and {@code $__auto}, and leaves any other reference as written. */
    public static String expandVariables(String query, Duration interval, Duration range) {
        return DashboardVariables.expand(AUTO.matcher(query).replaceAll("\\$__interval"), interval, range);
    }

    private static LogEngine engine() {
        return new LogEngine(LogStore.get(), LogLimits.DEFAULT);
    }

    public static LogsResult search(LogsRequest request) {
        return engine().search(request);
    }

    public static LogMetrics measure(MetricRequest request) {
        return engine().measure(request);
    }

    public static PromResult runMetric(MetricRequest request) {
        return measure(request).result();
    }

    /** The stream labels of the matching lines and detected_level, sorted. */
    public static List<String> labelNames(LogLookup lookup) {
        return engine().labelNames(lookup);
    }

    /** The values of any label of the matching lines, metadata included. */
    public static List<String> labelValues(LogLookup lookup, String name) {
        return engine().labelValues(lookup, name);
    }

    /** The distinct streams of the matching lines. */
    public static List<Labels> series(LogLookup lookup) {
        return engine().series(lookup);
    }

    /** Metadata, and the fields of JSON and logfmt lines. */
    public static List<DetectedField> detectedFields(LogLookup lookup) {
        return engine().detectedFields(lookup);
    }

    public static IndexStats estimate(LogLookup lookup) {
        return engine().estimate(lookup);
    }
}
