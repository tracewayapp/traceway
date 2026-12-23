package com.tracewayapp.traceway.queries.widget;

/** Widget sources that hold a query in PromQL, LogQL or TraceQL instead of a metric name and an aggregation. */
public final class WidgetQueries {
    public static final String PROMQL = "promql";
    public static final String LOGQL = "logql";
    public static final String TRACEQL = "traceql";

    private WidgetQueries() {}

    /** Whether a widget source of this type holds a query. */
    public static boolean isQuerySource(String type) {
        return PROMQL.equals(type) || LOGQL.equals(type) || TRACEQL.equals(type);
    }

    /** Why a source cannot be saved, empty when it can. */
    public static String validate(String type, String query) {
        throw new UnsupportedOperationException("not ported yet");
    }

    /**
     * Evaluates a source. What the user can fix is a {@link WidgetResult#problem}; anything else is thrown and answers
     * 500.
     */
    public static WidgetResult run(String type, WidgetRequest request) {
        throw new UnsupportedOperationException("not ported yet");
    }
}
