package com.tracewayapp.traceway.services.metrics.widget;

import org.junit.jupiter.api.Test;

import static com.tracewayapp.traceway.services.metrics.widget.WidgetQueries.LOGQL;
import static com.tracewayapp.traceway.services.metrics.widget.WidgetQueries.PROMQL;
import static com.tracewayapp.traceway.services.metrics.widget.WidgetQueries.TRACEQL;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class WidgetQueriesTest {
    private static void assertRefused(String part, String type, String query) {
        String problem = WidgetQueries.validate(type, query);
        assertTrue(problem.contains(part), problem);
    }

    @Test
    void sourcesThatHoldAQuery() {
        assertTrue(WidgetQueries.isQuerySource(PROMQL) && WidgetQueries.isQuerySource(LOGQL) && WidgetQueries.isQuerySource(TRACEQL));
        assertFalse(WidgetQueries.isQuerySource("metric") || WidgetQueries.isQuerySource("") || WidgetQueries.isQuerySource(null));
    }

    @Test
    void takesQueriesThatReturnNumbers() {
        assertEquals("", WidgetQueries.validate(PROMQL, "sum(rate(up[$__rate_interval]))"));
        assertEquals("", WidgetQueries.validate(PROMQL, "1"));
        assertEquals("", WidgetQueries.validate(LOGQL, "sum(rate({service_name=\"api\"} |= \"x\" [$__interval]))"));
        assertEquals("", WidgetQueries.validate(TRACEQL, "{ status = error } | rate() by (resource.service.name)"));
    }

    @Test
    void refusesOthers() {
        assertEquals("a PromQL source needs a query", WidgetQueries.validate(PROMQL, " "));
        assertEquals("a LogQL source needs a query", WidgetQueries.validate(LOGQL, ""));
        assertEquals("a TraceQL source needs a query", WidgetQueries.validate(TRACEQL, ""));
        assertRefused("PromQL: ", PROMQL, "sum(");
        assertRefused("PromQL: the query returns a range vector", PROMQL, "{\"http.server.requests\"}[5m]");
        assertRefused("PromQL: the query returns a string", PROMQL, "\"text\"");
        assertRefused("LogQL: a widget charts numbers, so its query must be a metric query", LOGQL, "{service_name=\"api\"}");
        assertRefused("TraceQL: a widget needs a metrics query", TRACEQL, "{ status = error }");
    }
}
