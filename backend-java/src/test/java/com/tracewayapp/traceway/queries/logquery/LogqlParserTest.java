package com.tracewayapp.traceway.queries.logquery;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.tracewayapp.traceway.queries.QueryError;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

/** The cases of Go's syntax_test.go. */
class LogqlParserTest {
    private static final Duration MINUTE = Duration.ofMinutes(1);
    private static final Duration HOUR = Duration.ofHours(1);

    static LogExpr log(String query) {
        return assertInstanceOf(LoggedLines.class, LogQuery.parse(query)).expr();
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "{service_name=\"api\"}",
        "{service_name=\"api\", detected_level=~\"error|warn\"} |= \"timeout\" != \"retry\"",
        "{service_name=\"api\"} |~ \"(?i)fail\" or \"panic\" !~ \"health\"",
        "{service_name=\"api\"} |> \"<_> GET <path> <_>\"",
        "{service_name=\"api\"} | json | status >= 500 and method=\"GET\"",
        "{service_name=\"api\"} | json status=\"response.status\", ua=\"headers[\\\"User-Agent\\\"]\"",
        "{service_name=\"api\"} | logfmt --strict --keep-empty | duration > 1.5s or size >= 10KB",
        "{service_name=\"api\"} | logfmt level, msg=\"message\"",
        "{service_name=\"api\"} | regexp \"(?P<method>\\\\w+) (?P<path>\\\\S+)\"",
        "{service_name=\"api\"} | pattern \"<ip> - <_> \\\"<method> <path>\\\"\"",
        "{service_name=\"api\"} | line_format `{{.service_name | ToUpper}}: {{__line__}}`",
        "{service_name=\"api\"} | label_format svc=service_name, msg=\"{{.detected_level}}\"",
        "{service_name=\"api\"} | drop trace_id, span_id, __error__=\"JSONParserErr\"",
        "{service_name=\"api\"} | keep service_name, detected_level",
        "{service_name=\"api\"} | decolorize | unpack",
        "{service_name=\"api\"} | json | (status = 500 or status = 502) , method != \"HEAD\"",
        "{service_name=\"api\"} | json | status > -1",
        "({service_name=\"api\"} |= \"x\")",
        "{service_name=\"api\"} # a comment",
        "{\"service_name\"=\"api\"}"
    })
    void logQueries(String query) {
        assertNotNull(log(query));
    }

    @ParameterizedTest
    @CsvSource(delimiterString = " => ", quoteCharacter = '\0', value = {
        "count_over_time({service_name=\"api\"}[5m]) => 1",
        "sum by (detected_level) (count_over_time({service_name=\"api\"} | drop __error__ [1m])) => 1",
        "sum(rate({service_name=\"api\"} |= \"error\" [5m])) / sum(rate({service_name=\"api\"}[5m])) => 2",
        "quantile_over_time(0.99, {service_name=\"api\"} | json | unwrap duration(latency) | __error__=\"\" [5m]) by (route) => 1",
        "topk(5, sum by (route) (bytes_rate({service_name=\"api\"}[1h] offset 1h))) => 1",
        "avg_over_time({service_name=\"api\"} | logfmt | unwrap bytes(size) [10m]) => 1",
        "absent_over_time({service_name=\"cron\"}[10m]) => 1",
        "count_over_time(({service_name=\"api\"} | json)[5m]) => 1",
        "label_replace(count_over_time({service_name=\"api\"}[5m]), \"svc\", \"$1\", \"service_name\", \"(.*)\") => 1",
        "vector(1)+vector(1) => 0",
        "sum(count_over_time({service_name=\"api\"}[5m])) > bool 10 => 1"
    })
    void metricQueries(String query, int aggregations) {
        assertEquals(aggregations, assertInstanceOf(MetricQuery.class, LogQuery.parse(query)).aggregations().size());
    }

    @Test
    void rangeAggregation() {
        MetricQuery query = (MetricQuery) LogQuery.parse(
            "quantile_over_time(0.95, {service_name=\"api\"} | json | unwrap duration_seconds(took) [5m] offset 10m) by (route)");
        RangeAggregation aggregation = query.aggregations().getFirst();
        assertEquals("quantile_over_time", aggregation.function());
        assertEquals(0.95, aggregation.parameter());
        assertEquals(Duration.ofMinutes(5).toNanos(), aggregation.range());
        assertEquals(Duration.ofMinutes(10).toNanos(), aggregation.offset());
        assertEquals(new Unwrap("took", Units.DURATION), aggregation.expr().unwrap());
        assertEquals(new Grouping(false, List.of("route")), aggregation.grouping());
        assertEquals("__logql_0__", query.expr().toString());
    }

    @ParameterizedTest
    @CsvSource(delimiterString = " => ", quoteCharacter = '\0', value = {
        "{} => at least one label matcher",
        "{service_name=~\".*\"} => empty-compatible",
        "{service_name=\"api\"} | unwrap latency => only be used inside a range aggregation",
        "count_over_time({service_name=\"api\"} | json | unwrap x [5m]) => cannot take an unwrapped value",
        "sum_over_time({service_name=\"api\"}[5m]) => needs an unwrapped value",
        "count_over_time({service_name=\"api\"}[5m]) by (x) => grouping is only allowed",
        "rate_counter({service_name=\"api\"} | unwrap x [5m]) => not supported",
        "sum(http_requests_total) => is not a LogQL expression",
        "rate(http_requests_total[5m]) => expected \"{\"",
        "deriv(sum(count_over_time({service_name=\"api\"}[1m]))[1h:5m]) => subqueries",
        "{service_name=\"api\"} + 1 => unexpected",
        "sum(count_over_time({service_name=\"api\"}[5m])) + {service_name=\"web\"} => stream selector can only appear",
        "{service_name=\"api\"} |= ip(\"10.0.0.1\") => ip() line filter is not supported",
        "{service_name=\"api\"} | regexp \"(\\\\w+)\" => no named capture group",
        "{service_name=\"api\"} | pattern \"<a><b>\" => separated by literal text",
        "{service_name=\"api\"} | status > \"x\" => compares numbers",
        "count_over_time({service_name=\"api\"}[$__auto]) => variable the client should have replaced",
        "quantile_over_time(2, {service_name=\"api\"} | unwrap x [5m]) => between 0 and 1",
        "count_over_time({service_name=\"api\"}[700h] offset 30h) => at most"
    })
    void rejects(String query, String message) {
        String got = assertThrows(QueryError.class, () -> LogQuery.parse(query)).getMessage();
        assertTrue(got.contains(message), got);
    }

    @Test
    void rejectsALongQuery() {
        String query = " ".repeat(LogQuery.MAX_QUERY_LENGTH + 1);
        assertTrue(assertThrows(QueryError.class, () -> LogQuery.parse(query)).getMessage().contains("at most"));
    }

    @ParameterizedTest
    @CsvSource(delimiterString = " => ", quoteCharacter = '\0', value = {
        "{service_name=\"api\"} => 1 [] [] true",
        "{service_name=~\"api|web\", detected_level!=\"debug\"} |= \"x\" != \"y\" or \"z\" => 2 [x] [y, z] true",
        "{service_name=~\"a\\\\.b|c-d\"} => 1 [] [] true",
        "{service_name=~\"api.*\"} => 0 [] [] false",
        "{service_name=\"api\", host_name=\"a\"} => 1 [] [] false",
        "{service_name=\"api\", region=\"eu\"} | detected_level=\"error\" | __error__=\"\" => 3 [] [] true",
        "{service_name=\"api\"} |~ \"x\" |= \"y\" => 1 [y] [] false",
        "{service_name=\"api\"} | json | status=\"500\" |= \"y\" => 1 [y] [] false",
        "{service_name=\"api\"} | line_format \"{{.x}}\" |= \"y\" => 1 [] [] false",
        "{service_name=\"api\"} | drop __error__ |= \"y\" => 1 [y] [] true",
        "{service_name=\"api\"} | json | detected_level=\"error\" => 1 [] [] false"
    })
    void plansWhatSqlCanApply(String query, String plan) {
        QueryPlan got = QueryPlan.of(log(query));
        LogFilter filter = got.filter(null, null, null);
        assertEquals(plan, filter.conditions().size() + " " + filter.contains() + " " + filter.excludes() + " " + got.isExact());
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "sum(count_over_time({service_name=\"$service\"}[$__auto]))",
        "count_over_time({service_name=\"api\"} |= \"${needle}\" [5m])",
        "count_over_time({service_name=\"api\"} |= \"text\" or \"$needle\" [5m])",
        "count_over_time({service_name=\"api\"} | status=\"[[code]]\" [5m])",
        "sum_over_time({service_name=\"api\"} | unwrap size | status=\"$code\" [5m])",
        "\"text\"",
        "__logql_0__",
        "count_over_time({service_name=\"api\"}[200y] offset 200y)",
        "count_over_time({service_name=\"api\"} | line_format \"{{range 10}}{{end}}\" [5m])"
    })
    void rejectsInADashboard(String query) {
        assertThrows(QueryError.class, () -> LogQuery.parseDashboard(query, MINUTE, HOUR));
    }

    @Test
    void namesTheUnknownDashboardVariable() {
        QueryError e = assertThrows(QueryError.class,
            () -> LogQuery.parseDashboard("count_over_time({service_name=\"${service}\"}[$__auto])", MINUTE, HOUR));
        assertEquals("parse error at position 31: unknown dashboard variable $service", e.getMessage());
    }

    @Test
    void templatesAndLabelReplaceHaveVariablesOfTheirOwn() {
        assertNotNull(LogQuery.parseDashboard("label_replace(count_over_time({service_name=\"api\"}"
            + " | line_format \"{{$msg := __line__}}{{$msg}}\" |= \"$1\" [5m]), \"svc\", \"${service}\", \"service_name\","
            + " \"(?P<service>.*)\")", MINUTE, HOUR));
    }

    @ParameterizedTest
    @ValueSource(strings = {"json", "unpack"})
    void parsedLabelsDoNotOverwriteStoredOnes(String parser) {
        LogLine line = new LogLine(0, "", "", "", 0, "", "{\"status\":\"parsed\",\"a.b\":\"first\",\"a_b\":\"second\",\"__error_details__\":\"text\"}",
            Map.of("status", "original", "status_extracted", "stored", "__error__", "data"), "", Map.of(), Map.of());
        LineLabels labels = LineLabels.of(line);
        log("{service_name=\"app\"} | " + parser).process(line, labels);
        assertFalse(labels.hasError());
        assertFalse(labels.has(LineLabels.ERROR_DETAILS));
        assertEquals("stored", labels.get("status_extracted"));
        assertEquals("parsed", labels.get("status_extracted_extracted"));
        assertEquals("second", labels.get("a_b"));
    }

    @Test
    void extractsQuotedKeysAndRenames() {
        LogLine line = LogFixture.line(LogFixture.T0, "api", "", "{\"headers\":{\"x]y\":\"2µs\"}}", Map.of(), Map.of());
        LineLabels labels = LineLabels.of(line);
        assertNotNull(log("{service_name=\"api\"} | json duration=\"headers[\\\"x]y\\\"]\" | duration > 1µs"
            + " | label_format dst=duration, duration=missing").process(line, labels));
        assertEquals("2µs", labels.get("dst"));
        assertFalse(labels.has("duration"));
    }
}
