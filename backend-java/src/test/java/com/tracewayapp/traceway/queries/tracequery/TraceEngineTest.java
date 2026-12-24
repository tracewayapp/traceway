package com.tracewayapp.traceway.queries.tracequery;

import static com.tracewayapp.traceway.queries.tracequery.TraceFixture.T0;
import static com.tracewayapp.traceway.queries.tracequery.TraceFixture.decimal;
import static com.tracewayapp.traceway.queries.tracequery.TraceFixture.text;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.tracewayapp.traceway.config.Storage;
import com.tracewayapp.traceway.queries.QueryError;
import com.tracewayapp.traceway.queries.promql.engine.FloatPoints;
import com.tracewayapp.traceway.queries.promql.engine.Interruption;
import com.tracewayapp.traceway.queries.text.GoDuration;
import com.tracewayapp.traceway.queries.text.GoFloat;
import com.tracewayapp.traceway.queries.text.GoStrings;
import com.tracewayapp.traceway.queries.tracequery.TraceFixture.TestSpan;
import com.tracewayapp.traceway.telemetry.OnEmbeddedStores;
import com.tracewayapp.traceway.telemetry.store.SpanWrite;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.ValueSource;

/** The cases of Go's engine_sqlite_test.go, metrics_sqlite_test.go and metrics_test.go. */
@OnEmbeddedStores
class TraceEngineTest {
    private static final Duration SECOND = Duration.ofSeconds(1);
    private static final Duration FIVE_MINUTES = Duration.ofMinutes(5);
    private static final int TRACES = TraceFixture.TRACES;

    @TempDir
    Path directory;
    private final Storage storage;
    private TraceFixture traces;

    TraceEngineTest(Storage storage) {
        this.storage = storage;
    }

    @BeforeEach
    void create() {
        traces = new TraceFixture(directory, storage);
    }

    @AfterEach
    void close() {
        traces.close();
    }

    private List<SpanSeries> run(TraceLimits limits, TraceqlQuery query, Instant start, Instant end, Duration step) {
        return new TraceEngine(traces.store, limits).metrics(new TraceMetricsRequest(traces.project, query, start, end, step, null));
    }

    private String metrics(String query, Instant start, Instant end, Duration step) {
        return run(TraceLimits.DEFAULT, TraceQuery.parse(query), start, end, step).stream().map(series -> {
            String labels = series.labels().stream().map(label -> label.name() + "=" + GoStrings.quote(label.value().text()))
                .collect(Collectors.joining(", ", "{", "}"));
            StringBuilder text = new StringBuilder(labels);
            FloatPoints points = series.points();
            for (int i = 0; i < points.size(); i++) {
                long offset = Duration.between(T0, Instant.ofEpochMilli(points.time(i))).toNanos();
                text.append(' ').append(GoDuration.format(offset)).append('=').append(GoFloat.g(points.value(i)));
            }
            return text.toString();
        }).collect(Collectors.joining("\n"));
    }

    /** An instant query over the second before and after the first trace. */
    private String metrics(String query) {
        return metrics(query, T0.minus(SECOND), T0.plus(SECOND), null);
    }

    static Stream<Arguments> filters() {
        return Stream.of(
            Arguments.of("{ trace:id = \"0000000000000000000000000000000A\" }", 2),
            Arguments.of("{ \"00000000-0000-0000-0000-00000000000A\" = trace:id }", 2),
            Arguments.of("{ trace:id != \"0000000000000000000000000000000A\" }", 2 * TRACES + TRACES / 4 - 2),
            Arguments.of("{ }", 2 * TRACES + TRACES / 4),
            Arguments.of("{ resource.service.name = \"worker\" }", TRACES / 4),
            Arguments.of("{ status = error }", TRACES / 5),
            Arguments.of("{ span.http.route = \"/users\" }", TRACES / 2),
            Arguments.of("{ .http.status_code = 500 }", TRACES / 5),
            Arguments.of("{ kind = server } > { status = error }", TRACES / 5),
            Arguments.of("{ event.exception.message = \"deadlock\" }", TRACES / 5),
            Arguments.of("{ duration >= 100ms && kind = client }", TRACES / 10),
            Arguments.of("{ } | count() = 2", 2 * TRACES),
            Arguments.of("{ name = \"GET /orders\" && duration = 1ms }", 0),
            Arguments.of("{ name = \"GET /users\" } || { resource.service.name = \"worker\" }", TRACES / 2 + TRACES / 4));
    }

    @ParameterizedTest
    @MethodSource("filters")
    void countsWhatAFilterSelects(String query, int expected) {
        traces.insertTestTraces();
        String counted = metrics(query + " | count_over_time()", T0.minusSeconds(60), T0.plusSeconds(3600), null);
        assertEquals(expected == 0 ? "" : "{} 1h0m0s=" + expected, counted);
    }

    private static void requireRange(Instant start, Instant end) {
        TraceEngine.requireRange(start, end);
    }

    @Test
    void limitsTheRange() {
        Duration max = TraceQuery.MAX_RANGE;
        Instant earliest = Instant.EPOCH.plusNanos(Long.MIN_VALUE);
        Instant latest = Instant.EPOCH.plusNanos(Long.MAX_VALUE);
        assertThrows(QueryError.class, () -> requireRange(T0, T0.plus(max).plusNanos(1)));
        assertThrows(QueryError.class, () -> requireRange(T0, T0.minusNanos(1)));
        assertThrows(QueryError.class, () -> requireRange(earliest.plus(max), earliest.plus(max).plusSeconds(1)));
        assertThrows(QueryError.class, () -> requireRange(latest.minusSeconds(1), latest));
        assertDoesNotThrow(() -> requireRange(T0, T0.plus(max)));
    }

    static Stream<Arguments> functions() {
        String comparison = Stream.of("baseline", "baseline_total", "selection", "selection_total").flatMap(type -> Stream.of(
            "instrumentation:name=\"test\"", "resource.service.name=\"api\"", "span.db.system=\"postgresql\"", "span:kind=\"client\"",
            "span:name=\"SELECT\"", "span:status=\"" + (type.equals("selection") ? "error" : "unset") + "\"").map(label -> {
                String shown = type.endsWith("_total") ? label.substring(0, label.indexOf('=')) + "=\"nil\"" : label;
                return "{__meta_type=\"" + type + "\", " + shown + "} 0s=0 5m0s=" + (type.startsWith("selection") ? 2 : 8);
            })).collect(Collectors.joining("\n"));
        return Stream.of(
            Arguments.of("{ kind = server } | count_over_time()", "{} 0s=1 5m0s=10"),
            Arguments.of("{ kind = server } | rate() by (span.http.route)",
                "{span.http.route=\"/orders\"} 0s=0.0033333333333333335 5m0s=0.016666666666666666\n"
                    + "{span.http.route=\"/users\"} 0s=0 5m0s=0.016666666666666666"),
            Arguments.of("{ status = error } | count_over_time() by (resource.service.name)", "{resource.service.name=\"api\"} 0s=0 5m0s=2"),
            Arguments.of("{ kind = client } | max_over_time(duration)", "{} 5m0s=0.1"),
            Arguments.of("{ kind = client } | quantile_over_time(duration, 0.5)", "{p=\"0.5\"} 5m0s=0.055"),
            Arguments.of("{ kind = server } > { status = error } | count_over_time()", "{} 0s=0 5m0s=2"),
            Arguments.of("{ resource.service.name = \"worker\" } | count_over_time() | topk(1)", "{} 0s=0 5m0s=3"),
            Arguments.of("{ kind = client } | compare({ status = error }, 1)", comparison),
            Arguments.of("{ kind = client } | histogram_over_time(duration) by (resource.service.name)",
                "{resource.service.name=\"api\", __bucket=\"0.015625\"} 0s=0 5m0s=1\n"
                    + "{resource.service.name=\"api\", __bucket=\"0.03125\"} 0s=0 5m0s=2\n"
                    + "{resource.service.name=\"api\", __bucket=\"0.0625\"} 0s=0 5m0s=3\n"
                    + "{resource.service.name=\"api\", __bucket=\"0.125\"} 0s=0 5m0s=4"));
    }

    @ParameterizedTest
    @MethodSource("functions")
    void evaluatesOverSteps(String query, String expected) {
        traces.insertTestTraces();
        assertEquals(expected, metrics(query, T0, T0.plus(FIVE_MINUTES), FIVE_MINUTES));
    }

    @Test
    void dividesAnInstantRateByTheRange() {
        traces.insertTestTraces();
        List<SpanSeries> series = run(TraceLimits.DEFAULT, TraceQuery.parse("{ kind = server } | rate()"), T0.minus(SECOND),
            T0.plusSeconds(599), null);
        assertEquals(20.0 / 600, series.getFirst().points().value(0));
    }

    private static void assertRefused(Runnable query) {
        assertEquals(QueryError.Type.EXECUTION, assertThrows(QueryError.class, query::run).type());
    }

    @Test
    void limitsTheSpansItReads() {
        traces.insertTestTraces();
        assertRefused(() -> run(TraceLimits.DEFAULT.withSpans(10), TraceQuery.parse("{ kind = server } | rate()"), T0,
            T0.plus(FIVE_MINUTES), Duration.ofMinutes(1)));
    }

    @ParameterizedTest
    @ValueSource(strings = {"{} | count_over_time() by (name)", "{} | quantile_over_time(duration,.5,.9)", "{} | compare({status=error})"})
    void limitsTheResult(String query) {
        traces.insertTestTraces();
        for (TraceLimits limits : List.of(TraceLimits.DEFAULT.withGrid(100, 3), TraceLimits.DEFAULT.withGrid(1, 1000))) {
            assertRefused(() -> run(limits, TraceQuery.parse(query), T0, T0.plusSeconds(60), Duration.ofMinutes(1)));
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"rate()", "count_over_time()"})
    void intervalsWithoutSpansCountZero(String function) {
        traces.insertTestTraces();
        FloatPoints points = run(TraceLimits.DEFAULT, TraceQuery.parse("{status=error} | " + function), T0, T0.plusSeconds(60),
            Duration.ofMinutes(1)).getFirst().points();
        assertEquals(2, points.size());
        assertEquals(0, points.value(0));
        assertTrue(points.value(1) > 0);
    }

    @ParameterizedTest
    @CsvSource(delimiter = ';', value = {"{trace:rootName = \"outside\"} | count_over_time(); 0", "{trace:duration > 100ms} | count_over_time(); 0",
        "{childCount > 0} | count_over_time(); 0", "{} | count_over_time() by (trace:rootService); 1"})
    void tagFiltersLimitTheWholeTrace(String query, int expected) {
        traces.insert(1, T0, new TestSpan("outside", -1).resource(text("account", "b")),
            new TestSpan("inside", 0).at(1000, 1).with(text("account", "a")),
            new TestSpan("conflict", 1).at(2000, 0).resource(text("account", "b")).with(text("account", "a")));
        List<SpanSeries> series = run(TraceLimits.DEFAULT, TraceQuery.parse(query).withTagFilters(Map.of("account", "a")), T0.minus(SECOND),
            T0.plusSeconds(60), null);
        assertEquals(expected, series.size());
        if (expected == 1) {
            assertTrue(series.getFirst().labels().getFirst().value().isMissing());
            assertEquals(1, series.getFirst().points().value(0));
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"{kind=server} > {}", "{name=\"SELECT\"} && {kind=server}", "{name=\"SELECT\"} &< {kind=server}"})
    void relatesSpansAcrossTheEdgeOfTheRange(String query) {
        traces.insertTestTraces();
        assertEquals("{} 20ms=1", metrics(query + " | count_over_time()", T0.plusMillis(1), T0.plusMillis(20), null));
    }

    @Test
    void checksAConditionTooDeepForSql() {
        traces.insert(1, T0, new TestSpan("target", -1));
        traces.insert(2, T0, new TestSpan("other", -1));
        assertEquals("{} 1s=1", metrics("{" + "name=\"a\" || ".repeat(1050) + "name=\"target\"} | count_over_time()"));
    }

    @Test
    void knowsNativeSpansByTheirOwnIds() {
        String trace = "%032x".formatted(1);
        String root = "%032x".formatted(2);
        String child = "%032x".formatted(3);
        traces.insert(List.of(nativeSpan("root", trace, root, ""), nativeSpan("child", trace, child, root)));
        for (String query : List.of("{span:id = \"" + root + "\"} > {span:parentID = \"" + root + "\"}",
            "{span.traceway.native.span_id = \"" + child + "\"}", "{span.traceway.native.parent_span_id = \"" + root + "\"}")) {
            assertEquals("{span:id=\"" + child + "\"} 1s=1", metrics(query + " | count_over_time() by (span:id)"), query);
        }
    }

    private SpanWrite nativeSpan(String name, String trace, String id, String parent) {
        return new SpanWrite(traces.project, trace, id, parent, name, T0, SECOND.toNanos(), 0, 0, "", "", null, null, null);
    }

    @ParameterizedTest
    @ValueSource(strings = {"{} | compare({})", "{} | count_over_time() by (span.traceway.debug_ids)",
        "{event.traceway.debug_ids != nil} | count_over_time()"})
    void neverShowsSymbolicationIds(String query) {
        var ids = text("traceway.debug_ids", "private");
        traces.insert(1, T0, new TestSpan("root", -1).resource(ids).with(ids).event("", ids));
        String result = metrics(query);
        assertFalse(result.contains("private"), result);
        assertTrue(!query.startsWith("{event.") || result.isEmpty(), result);
    }

    @ParameterizedTest
    @ValueSource(strings = {"{name=\"old\"} | count_over_time()", "{} | {name=\"old\"} | count_over_time()"})
    void ignoresAVersionThatLostToOneOutsideTheRange(String query) {
        for (int i = 0; i < 2; i++) {
            traces.insert(i, T0, new TestSpan("old", -1).at(0, 1));
            traces.insert(i, T0.plusSeconds(i == 0 ? -60 : 60), new TestSpan("new", -1).at(0, 2));
        }
        assertEquals("", metrics(query));
    }

    @ParameterizedTest
    @CsvSource({"one, ''", "two, {} 1s=1"})
    void takesTheLastOfARepeatedAttribute(String value, String expected) {
        traces.insert(1, T0, new TestSpan("", -1).with(text("key", "one"), text("key", "two")));
        assertEquals(expected, metrics("{span.key=\"" + value + "\"} | count_over_time()"));
        assertEquals(expected, metrics("{} | {span.key=\"" + value + "\"} | count_over_time()"));
    }

    @Test
    void averagesLargeValues() {
        double[] values = {1e308, 1e308, -1e308};
        for (int i = 0; i < values.length; i++) {
            traces.insert(i, T0.plusSeconds(i), new TestSpan("", -1).with(decimal("v", values[i])));
        }
        assertEquals("{} 1s=1e+308", metrics("{} | avg_over_time(span.v)"));
        assertEquals("{} 2s=0", metrics("{} | avg_over_time(span.v)", T0, T0.plusSeconds(2), null));
        assertEquals("", metrics("{} | sum_over_time(span.v)"));
    }

    @Test
    void bucketsArePowersOfTwo() {
        for (double bound : new double[] {Double.MIN_VALUE, 1.0 / 1024, 1024, 1L << 50}) {
            assertEquals(bound, TraceEngine.bucket(bound));
            assertEquals(2 * bound, TraceEngine.bucket(Math.nextUp(bound)));
        }
        assertEquals(0.5, TraceEngine.bucket(0.3));
        assertEquals(2.5, TraceEngine.quantile(new double[] {1, 2, 3, 4}, 0.5));
    }

    @ParameterizedTest
    @CsvSource({"true, 2", "false, 1"})
    void ranksEachSampleTime(boolean isTop, double expected) {
        List<SpanSeries> ranked = SpanRanking.apply(new TraceqlQuery.Ranking(isTop, 1), List.of(series(1, 2), series(2, 1)),
            Interruption.after(SECOND));
        assertEquals(2, ranked.size());
        for (SpanSeries series : ranked) {
            assertEquals(1, series.points().size());
            assertEquals(expected, series.points().value(0));
        }
    }

    private static SpanSeries series(double... values) {
        FloatPoints points = new FloatPoints(values.length);
        for (int i = 0; i < values.length; i++) {
            points.add(i, values[i]);
        }
        return new SpanSeries(new ArrayList<>(), points);
    }
}
