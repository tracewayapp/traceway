package com.tracewayapp.traceway.queries.widget;

import com.tracewayapp.traceway.queries.QueryError;
import com.tracewayapp.traceway.queries.logquery.LogQuery;
import com.tracewayapp.traceway.queries.logquery.MetricQuery;
import com.tracewayapp.traceway.queries.logquery.MetricRequest;
import com.tracewayapp.traceway.queries.promql.engine.QueryValue;
import com.tracewayapp.traceway.queries.promql.parser.Expr;
import com.tracewayapp.traceway.queries.promql.parser.ValueType;
import com.tracewayapp.traceway.queries.promquery.PromQuery;
import com.tracewayapp.traceway.queries.promquery.PromRequest;
import com.tracewayapp.traceway.queries.tracequery.TraceMetricsRequest;
import com.tracewayapp.traceway.queries.tracequery.TraceQuery;
import com.tracewayapp.traceway.queries.tracequery.TraceqlQuery;
import com.tracewayapp.traceway.util.GoStrings;
import jakarta.inject.Inject;
import jakarta.inject.Singleton;
import java.time.Duration;
import java.time.Instant;
import java.util.function.Function;
import java.util.function.UnaryOperator;

/** Widget sources that hold a query in PromQL, LogQL or TraceQL instead of a metric name and an aggregation. */
@Singleton
public final class WidgetQueries {
    public static final String PROMQL = "promql";
    public static final String LOGQL = "logql";
    public static final String TRACEQL = "traceql";
    private static final int CLIENT_CLOSED_REQUEST = 499;

    private final PromQuery promQuery;
    private final LogQuery logQuery;
    private final TraceQuery traceQuery;

    @Inject
    WidgetQueries(PromQuery promQuery, LogQuery logQuery, TraceQuery traceQuery) {
        this.promQuery = promQuery;
        this.logQuery = logQuery;
        this.traceQuery = traceQuery;
    }

    /** Whether a widget source of this type holds a query. */
    public static boolean isQuerySource(String type) {
        return PROMQL.equals(type) || LOGQL.equals(type) || TRACEQL.equals(type);
    }

    private static String language(String type) {
        return switch (type) {
            case LOGQL -> "LogQL";
            case TRACEQL -> "TraceQL";
            default -> "PromQL";
        };
    }

    /** Why a source cannot be saved, empty when it can. */
    public static String validate(String type, String query) {
        String language = language(type);
        if (GoStrings.trimSpace(query).isEmpty()) {
            return "a " + language + " source needs a query";
        }
        try {
            String problem = switch (type) {
                case LOGQL -> {
                    LogQuery.parseDashboard(query, Duration.ofMinutes(1), Duration.ofHours(1));
                    yield "";
                }
                case TRACEQL -> TraceQuery.parse(query).isMetric() ? ""
                    : "a widget needs a metrics query, such as { } | rate() by (resource.service.name)";
                default -> problemOf(PromQuery.parseDashboard(query).type());
            };
            return problem.isEmpty() ? "" : language + ": " + problem;
        } catch (QueryError e) {
            return language + ": " + e.getMessage();
        }
    }

    private static String problemOf(ValueType type) {
        return switch (type) {
            case VECTOR, SCALAR -> "";
            case MATRIX -> WidgetSeries.RANGE_VECTOR;
            default -> "the query returns a " + type + "; a widget needs a number per series";
        };
    }

    /**
     * Evaluates a source. What the user can fix is a {@link WidgetResult#problem}; anything else is thrown and answers
     * 500.
     */
    public WidgetResult run(String type, WidgetRequest request) {
        try {
            return switch (type) {
                case LOGQL -> logql(request);
                case TRACEQL -> traceql(request);
                default -> promql(request);
            };
        } catch (QueryError e) {
            return switch (e.type()) {
                case BAD_DATA, EXECUTION -> WidgetResult.problem(422, language(type) + ": " + e.getMessage());
                case TIMEOUT -> WidgetResult.problem(504, e.getMessage());
                case CANCELED -> WidgetResult.problem(CLIENT_CLOSED_REQUEST, "the request was canceled");
                case INTERNAL -> throw e;
            };
        }
    }

    private static Duration interval(WidgetRequest request) {
        return Duration.ofMinutes(request.intervalMinutes());
    }

    private static Duration range(WidgetRequest request) {
        return Duration.between(request.from(), request.to());
    }

    /** Aligns times to the interval counted from 1970, as the queries of stored metrics bucket their charts. */
    private static UnaryOperator<Instant> aligned(WidgetRequest request) {
        long millis = interval(request).toMillis();
        return time -> Instant.ofEpochMilli(time.toEpochMilli() / millis * millis);
    }

    private WidgetResult promql(WidgetRequest request) {
        Expr expr = PromQuery.parseDashboard(request.query(), interval(request), range(request));
        Instant start = request.to();
        Instant end = request.to();
        if (!request.wholeRange()) {
            UnaryOperator<Instant> aligned = aligned(request);
            end = aligned.apply(request.to());
            start = aligned.apply(request.from());
            start = end.isBefore(start) ? end : start;
        }
        String text = PromQuery.expandVariables(request.query(), interval(request), range(request));
        QueryValue value = promQuery.run(new PromRequest(request.projectId(), text, expr, start, end,
            request.wholeRange() ? null : interval(request), request.tagFilters(), request.counters(), false, null,
            request.interruption())).value();
        return WidgetSeries.of(value, request.wholeRange(), request.hideQueryText(), UnaryOperator.identity());
    }

    /**
     * Evaluates a query whose samples look back, up to the end that was asked for, so that the latest data shows before the next
     * tick of the chart. The points are labeled with those ticks all the same, so that sources of any kind stack.
     */
    private static WidgetResult lookingBack(WidgetRequest request, boolean isInstant, Function<Instant, QueryValue> run) {
        Duration steps = isInstant ? Duration.ZERO : interval(request).multipliedBy(range(request).dividedBy(interval(request)));
        QueryValue value = run.apply(request.to().minus(steps));
        return WidgetSeries.of(value, isInstant, request.hideQueryText(), isInstant ? UnaryOperator.identity() : aligned(request));
    }

    private static void requireRange(WidgetRequest request, Duration max) {
        if (range(request).compareTo(max) > 0) {
            throw QueryError.badData("the query range exceeds " + max.toHours() + " hours");
        }
    }

    private WidgetResult logql(WidgetRequest request) {
        requireRange(request, LogQuery.MAX_RANGE);
        boolean isInstant = request.wholeRange();
        MetricQuery query = LogQuery.parseDashboard(request.query(), isInstant ? range(request) : interval(request), range(request));
        return lookingBack(request, isInstant, start -> logQuery.runMetric(new MetricRequest(request.projectId(), query, request
                .query(),
            start, request.to(), isInstant ? null : interval(request), request.tagFilters(), request.interruption())).value());
    }

    private WidgetResult traceql(WidgetRequest request) {
        requireRange(request, TraceQuery.MAX_RANGE);
        TraceqlQuery query = TraceQuery.parse(request.query()).withTagFilters(request.tagFilters());
        boolean isInstant = request.wholeRange() || request.instant();
        return lookingBack(request, isInstant, start -> traceQuery.metrics(new TraceMetricsRequest(request.projectId(), query,
            isInstant ? request.from() : start, request.to(), isInstant ? null : interval(request), request.interruption())));
    }
}
