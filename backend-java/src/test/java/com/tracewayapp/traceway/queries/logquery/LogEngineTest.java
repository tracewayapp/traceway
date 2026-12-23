package com.tracewayapp.traceway.queries.logquery;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.tracewayapp.traceway.config.Storage;
import com.tracewayapp.traceway.telemetry.OnEmbeddedStores;
import com.tracewayapp.traceway.queries.QueryError;
import com.tracewayapp.traceway.queries.promql.engine.FloatPoints;
import com.tracewayapp.traceway.queries.promql.engine.QueryValue;
import com.tracewayapp.traceway.queries.promql.labels.Labels;
import com.tracewayapp.traceway.queries.promql.labels.Matcher;
import com.tracewayapp.traceway.queries.text.GoFloat;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.function.Predicate;
import java.util.stream.Collectors;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

/** The cases of Go's engine_sqlite_test.go. */
@OnEmbeddedStores
class LogEngineTest {
    private static final Instant T0 = LogFixture.T0;
    private static final Duration MINUTE = Duration.ofMinutes(1);
    private static final Instant HALF_HOUR = T0.plus(Duration.ofMinutes(30));

    @TempDir
    Path directory;
    private final Storage storage;
    private LogFixture logs;
    private List<LogLine> lines;
    private LogLimits limits = LogLimits.DEFAULT;

    LogEngineTest(Storage storage) {
        this.storage = storage;
    }

    @AfterEach
    void close() {
        logs.close();
    }

    @BeforeEach
    void insert() {
        logs = new LogFixture(directory, storage);
        lines = logs.insertTestLogs();
    }

    private LogEngine engine() {
        return new LogEngine(logs.store, limits);
    }

    private static LogLimits limit(int lines, int series, int countRows, int points, int resultBytes) {
        return new LogLimits(lines, series, countRows, points, resultBytes, true);
    }

    private LogsResult search(String query, Instant end, int limit, boolean forward) {
        LoggedLines parsed = (LoggedLines) LogQuery.parse(query);
        return engine().search(new LogsRequest(logs.project, parsed, T0, end, limit, null, forward, null));
    }

    private List<LogsResult.Entry> search(String query, int limit, boolean forward) {
        return search(query, T0.plus(Duration.ofHours(1)), limit, forward).entries();
    }

    private List<LogsResult.Entry> search(String query) {
        return search(query, LogQuery.MAX_LIMIT, false);
    }

    private LogMetrics measure(MetricQuery query, String text, Instant start, Instant end, Duration step, Map<String, String> filters) {
        return engine().measure(new MetricRequest(logs.project, query, text, start, end, step, filters, null));
    }

    /** Series as text to their points as text, sorted. */
    private Map<String, String> measure(String text, Instant start, Instant end, Duration step) {
        QueryValue value = measure((MetricQuery) LogQuery.parse(text), text, start, end, step, Map.of()).result().value();
        Map<String, String> series = new TreeMap<>();
        switch (value) {
            case QueryValue.Matrix matrix -> matrix.series().forEach(one -> series.put(one.metric().toString(), points(one.floats())));
            case QueryValue.Vector vector -> vector.samples().forEach(one ->
                series.put(one.metric().toString(), GoFloat.g(one.value(), 14)));
            case QueryValue.Scalar scalar -> series.put("{}", GoFloat.g(scalar.value(), 14));
            case QueryValue.Text _ -> throw new AssertionError();
        }
        return series;
    }

    private Map<String, String> measure(String text, Instant at) {
        return measure(text, null, at, null);
    }

    private static String points(FloatPoints points) {
        List<String> texts = new ArrayList<>();
        for (int i = 0; i < points.size(); i++) {
            texts.add(points.time(i) + ":" + GoFloat.g(points.value(i), 12));
        }
        return String.join(" ", texts);
    }

    private static void fails(String message, org.junit.jupiter.api.function.Executable work) {
        String got = assertThrows(QueryError.class, work).getMessage();
        assertTrue(got.contains(message), got);
    }

    @Test
    void readsNewestFirst() {
        List<LogsResult.Entry> entries = search("{service_name=\"api\"} |= \"error\"", 5, false);
        assertEquals(5, entries.size());
        for (int i = 0; i < 5; i++) {
            assertEquals(LogFixture.nanos(T0.plusMillis((174 - 6 * i) * 10_000L + 250)), entries.get(i).nanos());
        }
        LogsResult.Entry entry = entries.getFirst();
        assertEquals("{host_name=\"h1\", region=\"eu\", service_name=\"api\"}", entry.stream().toString());
        assertEquals("error", entry.metadata().get("detected_level"));
        assertEquals("/checkout", entry.metadata().get("http_route"));
        assertEquals("api.handler", entry.metadata().get("scope_name"));
        assertTrue(entry.metadata().has("trace_id"));

        List<LogsResult.Entry> forward = search("{service_name=\"api\"} |= \"error\"", 2, true);
        assertEquals(List.of(LogFixture.nanos(T0.plusMillis(250)), LogFixture.nanos(T0.plusMillis(60_250))),
            forward.stream().map(LogsResult.Entry::nanos).toList());

        assertEquals(List.of("orphan line"), search("{service_name=\"unknown_service\"}").stream().map(LogsResult.Entry::line).toList());
    }

    @ParameterizedTest
    @CsvSource(delimiterString = " => ", quoteCharacter = '\0', value = {
        "{service_name=\"api\"} | json | status >= 500 => 30",
        "{service_name=\"api\"} | json | latency > 80ms and status == 200 => 30",
        "{service_name=\"api\"} | json code=\"status\" | code=\"500\" => 30",
        "{service_name=\"api\"} | json | line_format \"{{.status}} {{.route | ToUpper}}\" |= \"500 /CHECKOUT\" => 30",
        "{service_name=\"api\"} | json | label_format path=route, code=\"x{{.status}}\" | code=\"x500\" => 30",
        "{service_name=\"api\"} | json | keep service_name, status => 180",
        "{service_name=\"api\"} | drop host_name, trace_id => 180",
        "{service_name=\"web\"} | decolorize | logfmt | took >= 300ms => 45",
        "{service_name=\"web\"} | logfmt | size > 3KB => 36",
        "{service_name=\"web\"} | logfmt | level_extracted=\"warn\" or level=\"warn\" => 90",
        "{service_name=\"web\"} | pattern \"level=<lvl> msg=<_> took=<took> <_>\" | took=\"100ms\" => 45",
        "{service_name=\"web\"} |> \"level=warn <_> took=300ms <_>\" => 45",
        "{service_name=\"web\"} !> \"level=warn <_> took=300ms <_>\" => 45",
        "{service_name=\"api\"} | regexp \"\\\"status\\\":(?P<code>\\\\d+)\" | code=\"500\" => 30",
        "{service_name=\"api\"} | logfmt | __error__=\"LogfmtParserErr\" => 0",
        "{service_name=\"web\"} | json | __error__=\"JSONParserErr\" => 90",
        "{service_name=\"web\"} | json | __error__=\"\" => 0",
        "{region=~\"eu|us\", detected_level=\"warn\"} => 90",
        "{service_name=\"api\"} | user_id=\"0\" | http_route=\"/home\" => 30",
        "{service_name=\"api\"} |~ \"status\\\":5\\\\d\\\\d\" != \"health\" => 30",
        "{service_name=\"api\"} |= \"failed\" or \"nothing\" => 30",
        // A numeric filter on a value that is no number sets __error__, so SQL must not take it for one that matches nothing.
        "{service_name=\"api\"} | region > 5 | __error__=\"LabelFilterErr\" => 180",
        "{service_name=\"api\"} | region > 5 | __error__!=\"\" => 180"
    })
    void pipelines(String query, int count) {
        assertEquals(count, search(query).size());
    }

    @Test
    void pipelinesChangeLinesAndLabels() {
        LogsResult.Entry json = search("{service_name=\"api\"} | json | status >= 500", 1, false).getFirst();
        assertEquals("/checkout", json.parsed().get("route"));
        assertEquals("500 /CHECKOUT", search("{service_name=\"api\"} | json | line_format \"{{.status}} {{.route | ToUpper}}\" |= \"500\"",
            1, false).getFirst().line());
        LogsResult.Entry renamed = search("{service_name=\"api\"} | json | label_format path=route, code=\"x{{.status}}\" | code=\"x500\"",
            1, false).getFirst();
        assertFalse(renamed.parsed().has("route"));
        assertEquals("/checkout", renamed.parsed().get("path"));
        LogsResult.Entry kept = search("{service_name=\"api\"} | json | keep service_name, status", 1, false).getFirst();
        assertEquals("{service_name=\"api\"}", kept.stream().toString());
        assertEquals(Labels.EMPTY, kept.metadata());
        assertEquals(List.of("status"), List.copyOf(kept.parsed().toMap().keySet()));
        LogsResult.Entry plain = search("{service_name=\"web\"} | decolorize | logfmt", 1, false).getFirst();
        assertFalse(plain.line().contains("\u001b"));
        assertEquals("slow page", plain.parsed().get("msg"));
    }

    private String countByHand(Predicate<LogLine> matches, Instant start, Instant end, Duration step, Duration range) {
        List<String> points = new ArrayList<>();
        for (Instant at = start; !at.isAfter(end); at = at.plus(step)) {
            long until = LogFixture.nanos(at);
            long count = lines.stream().filter(matches).filter(line -> line.nanos() > until - range.toNanos() && line.nanos() <= until).count();
            if (count > 0) {
                points.add(at.toEpochMilli() + ":" + count);
            }
        }
        return String.join(" ", points);
    }

    @ParameterizedTest
    @ValueSource(ints = {10, 45, 120})
    void countsLikeACountByHand(int seconds) {
        Instant start = T0.plus(Duration.ofMinutes(2)).plusMillis(17);
        Instant end = T0.plus(Duration.ofMinutes(31));
        Duration step = Duration.ofSeconds(seconds);
        String want = countByHand(line -> line.serviceName().equals("api") && line.body().contains("error"), start, end, step, MINUTE);
        String count = "count_over_time({service_name=\"api\"} |= \"error\" [1m])";
        assertEquals(List.of(want), List.copyOf(measure(count, start, end, step).values()));
        assertEquals(Map.of("{}", want), measure("sum(" + count + ")", start, end, step));
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "sum(count_over_time({service_name=\"api\"}[1m]))",
        "sum by (detected_level) (count_over_time({service_name=~\"api|web\"} |= \"e\" [5m]))",
        "sum by (level, detected_level) (count_over_time({service_name=~\".+\"} | drop __error__ [1m]))",
        "sum by (service_name, region) (rate({region=~\"eu|us\"} != \"orphan\" [2m]))",
        "sum by (service_name) (bytes_over_time({service_name=~\"api|web|unknown_service\"}[2m] offset 1m))",
        "sum(bytes_rate({detected_level=~\"warn|error|info\"} | detected_level=~\"warn|error\" [90s]))",
        "sum by (host) (count_over_time({service_name=\"web\", host!=\"x\"}[1m]))"
    })
    void theDatabaseCountsLikeALineByLineCount(String query) {
        Instant start = T0.minus(Duration.ofMinutes(3)).plusMillis(333);
        Instant end = T0.plus(Duration.ofMinutes(33));
        for (Duration step : List.of(Duration.ofSeconds(15), Duration.ofSeconds(50))) {
            limits = LogLimits.DEFAULT;
            Map<String, String> counted = measure(query, start, end, step);
            limits = new LogLimits(5_000_000, 50_000, 100_000, 10_000_000, 32 << 20, false);
            assertFalse(counted.isEmpty());
            assertEquals(measure(query, start, end, step), counted);
        }
    }

    @ParameterizedTest
    @CsvSource(delimiterString = " => ", quoteCharacter = '\0', value = {
        "vector(1)+vector(1) => {} 2",
        "min_over_time({service_name=\"api\"} | json | unwrap duration(latency) | latency > 80ms [30m]) by (service_name) => {service_name=\"api\"} 0.09",
        "sum by (detected_level) (count_over_time({service_name=\"api\"}[30m])) => {detected_level=\"error\"} 30; {detected_level=\"info\"} 150",
        "count_over_time({service_name=\"api\"} |= \"error\" [30m]) => {host_name=\"h1\", region=\"eu\", service_name=\"api\"} 30",
        "sum by (http_route) (count_over_time({service_name=\"api\"}[30m])) => {http_route=\"/checkout\"} 30; {http_route=\"/home\"} 150",
        "max_over_time({service_name=\"api\"} | json | unwrap duration(latency) [30m]) by (route) => {route=\"/checkout\"} 0.09; {route=\"/home\"} 0.1",
        "min_over_time({service_name=\"api\"} | json | unwrap duration(latency) [30m]) by (route) => {route=\"/checkout\"} 0.01; {route=\"/home\"} 0.01",
        "sum_over_time({service_name=\"api\"} | json | status=\"500\" | unwrap status [30m]) by (service_name) => {service_name=\"api\"} 15000",
        "sum_over_time({service_name=\"api\"} | json | status=\"500\" | keep service_name, status | unwrap status [30m]) => {service_name=\"api\"} 15000",
        "quantile_over_time(0.5, {service_name=\"api\"} | json | unwrap duration(latency) [30m]) by (service_name) => {service_name=\"api\"} 0.055",
        "avg_over_time({service_name=\"web\"} | logfmt | unwrap bytes(size) [30m]) by (service_name) => {service_name=\"web\"} 3000",
        "last_over_time({service_name=\"web\"} | logfmt | unwrap duration(took) [30m]) by (service_name) => {service_name=\"web\"} 0.3",
        "stddev_over_time({service_name=\"api\"} | json | unwrap status [30m]) by (service_name) => {service_name=\"api\"} 111.80339887499",
        "sum(rate({service_name=\"api\"} |= \"error\" [10m])) / sum(rate({service_name=\"api\"}[10m])) => {} 0.16666666666667",
        "topk(1, sum by (service_name) (count_over_time({region=~\".+\"}[30m]))) => {service_name=\"api\"} 180",
        "absent_over_time({service_name=\"cron\"}[5m]) => {service_name=\"cron\"} 1",
        "label_replace(sum by (service_name) (count_over_time({service_name=\"web\"}[30m])), \"svc\", \"$1\", \"service_name\", \"(.*)\") => {service_name=\"web\", svc=\"web\"} 90",
        "sum(count_over_time({service_name=\"api\"} | json | __error__=\"\" [30m])) => {} 180"
    })
    void metrics(String query, String want) {
        assertEquals(want, measure(query, HALF_HOUR).entrySet().stream().map(e -> e.getKey() + " " + e.getValue())
            .collect(Collectors.joining("; ")));
    }

    @Test
    void absenceOfWhatIsPresent() {
        assertEquals(Map.of(), measure("absent_over_time({service_name=\"api\"}[5m])", HALF_HOUR));
    }

    @Test
    void aPipelineErrorFailsAMetricQuery() {
        fails("JSONParserErr", () -> measure("sum(count_over_time({service_name=\"web\"} | json [5m]))", T0.plus(Duration.ofMinutes(10))));
    }

    @Test
    void stopsAtTheReadLimit() {
        limits = limit(50, 50_000, 100_000, 10_000_000, 32 << 20);
        fails("more than 50 log lines", () -> search("{service_name=\"api\"} |~ \"nothing matches this\"", 100, false));
    }

    private LogLookup lookup(String... selectors) {
        List<List<Matcher>> parsed = List.of(selectors).stream().map(s -> ((LoggedLines) LogQuery.parse(s)).expr().matchers()).toList();
        return new LogLookup(logs.project, parsed, T0, T0.plus(Duration.ofHours(1)), null);
    }

    @Test
    void lookups() {
        assertEquals(List.of("detected_level", "host_name", "region", "service_name"), engine().labelNames(lookup()));
        assertEquals(List.of("h2"), engine().labelValues(lookup("{service_name=\"web\"}"), "host_name"));
        assertEquals(3, engine().series(lookup()).size());
        assertEquals(2, engine().series(lookup("{service_name=\"api\"}", "{service_name=\"web\"}")).size());
        Map<String, String> types = engine().detectedFields(lookup()).stream()
            .collect(Collectors.toMap(DetectedField::label, DetectedField::type));
        assertEquals("int", types.get("user_id"));
        assertEquals("string", types.get("http_route"));
        assertEquals("string", types.get("trace_id"));
        assertEquals("duration", types.get("latency"));
        IndexStats stats = engine().estimate(lookup("{service_name=\"api\"}"));
        assertEquals(LogFixture.LINES, stats.entries());
        assertEquals(1, stats.streams());
    }

    @Test
    void anAttributeCannotReplaceTheLevel() {
        logs.insert(logs.project, List.of(LogFixture.line(T0.plusSeconds(60), "shadow", "INFO", "attribute named like the level",
            Map.of("detected.level", "custom"), Map.of())));
        assertEquals(1, search("{service_name=\"shadow\", detected_level=\"info\"}").size());
        assertEquals(1, search("{service_name=\"shadow\"} | line_format \"{\\\"a\\\":1} tail\" | json | __error__=\"JSONParserErr\"").size());
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "{{add 9223372036854775807 1}}", "{{mul 9223372036854775807 2}}",
        "{{repeat 1000 (repeat 1000 \"x\")}}",
        "{{replace \"x\" (repeat 1000 \"a\") (repeat 1000 \"x\")}}",
        "{{regexReplaceAll \"x\" (repeat 1000 \"x\") (repeat 1000 \"a\")}}",
        "{{printf \"%[1]*s\" 100000 \"a\"}}",
        "{{printf \"%0100000d\" 1}}",
        "{{$v := repeat 1000 (repeat 40 \"x\")}}{{print $v $v}}",
        "{{$v := repeat 1000 (repeat 40 \"x\")}}{{html $v $v}}",
        "{{b64enc (repeat 1000 (repeat 50 \"x\"))}}",
        "{{printf \"%*d\" 100000 1}}"
    })
    void boundsWhatATemplateRenders(String template) {
        LogsResult.Entry entry = search("{service_name=\"api\"} | line_format `" + template + "`", 1, false).getFirst();
        assertEquals("TemplateFormatErr", entry.parsed().get(LineLabels.ERROR));
        assertTrue(entry.line().length() <= 64 << 10);
    }

    @Test
    void boundsTheSamples() {
        limits = limit(5_000_000, 50_000, 100_000, 100, 32 << 20);
        fails("more than 100 samples", () ->
            measure("count_over_time({service_name=\"api\"} | json [5m])", T0, HALF_HOUR, Duration.ofSeconds(10)));
    }

    @Test
    void readsLinesWhenTheDatabaseWouldCountTooManyGroups() {
        MetricQuery query = (MetricQuery) LogQuery.parse("sum by (service_name) (count_over_time({service_name=~\"api|web\"}[30m]))");
        limits = limit(269, 50_000, 100_000, 10_000_000, 32 << 20);
        fails("269 log lines", () -> measure(query, "", null, HALF_HOUR, null, null));
        limits = limit(270, 1, 100_000, 10_000_000, 32 << 20);
        fails("1 series", () -> measure(query, "", null, HALF_HOUR, null, null));
        limits = limit(270, 2, 1, 10_000_000, 32 << 20);
        LogMetrics got = measure(query, "", null, HALF_HOUR, null, null);
        assertEquals(270, got.stats().lines());
        assertEquals(2, ((QueryValue.Vector) got.result().value()).samples().size());
    }

    @Test
    void linesBetweenWindowsAreNotRead() {
        // The orphan at 5m is not JSON, but it is outside both windows.
        Map<String, String> got = measure("sum(count_over_time({service_name=~\"api|unknown_service\"} | json [1m]))",
            T0.plus(Duration.ofMinutes(4)), T0.plus(Duration.ofMinutes(6)), Duration.ofMinutes(2));
        assertEquals(2, got.get("{}").split(" ").length);
    }

    @Test
    void tagFiltersMatchTheExactKey() {
        List<LogLine> records = new ArrayList<>();
        for (Map<String, String> attributes : List.of(Map.of("account.id", "other", "account_id", "one"),
            Map.of("account.id", "one", "account_id", "other"), Map.of("account.id", "one"))) {
            records.add(LogFixture.line(T0, "checkout", "", "", attributes, Map.of()));
        }
        records.add(LogFixture.line(T0, "checkout", "", "", Map.of("account_id", "one"), Map.of("account_id", "other")));
        logs.insert(logs.project, records);
        MetricQuery query = LogQuery.parseDashboard("sum(count_over_time({service_name=\"checkout\"}[1m]))"
            + " + sum(count_over_time({service_name=\"checkout\"} |~ \".*\" [1m]))", MINUTE, Duration.ofHours(1));
        QueryValue.Vector value = (QueryValue.Vector) measure(query, "", null, T0, null, Map.of("account_id", "one")).result().value();
        assertEquals(List.of(2.0), value.samples().stream().map(sample -> sample.value()).toList());
    }

    @Test
    void anInstantBeforeTheEpoch() {
        Instant at = Instant.EPOCH.minusNanos(500_000);
        String query = "absent_over_time({service_name=\"api\"}[1m])";
        QueryValue value = measure((MetricQuery) LogQuery.parse(query), query, null, at, null, null).result().value();
        assertEquals(-1, ((QueryValue.Vector) value).samples().getFirst().time());
    }

    @Test
    void resultBudgets() {
        limits = limit(50, 50_000, 100_000, 10_000_000, 32 << 20);
        fails("50 log lines", () -> engine().estimate(lookup()));
        limits = limit(5_000_000, 50_000, 1, 10_000_000, 32 << 20);
        fails("service groups", () -> engine().estimate(lookup()));
        limits = limit(5_000_000, 50_000, 1, 10_000_000, 4096);
        fails("response budget", () -> engine().labelNames(lookup()));
        fails("response budget", () -> search("{service_name=\"api\"} | line_format \"{{repeat 1000 \\\"<\\\"}}\"", 1, false));
        fails("response budget", () -> search("{service_name=\"api\"} | label_format key=\"{{repeat 1000 \\\"<\\\"}}\"", 1, false));
    }

    @Test
    void labelBudget() {
        limits = limit(5_000_000, 50_000, 100_000, 10_000_000, 36);
        // Two rows of the database cost more than the group budget; line by line only two compact labels are held.
        String query = "sum by (service_name) (count_over_time({service_name=~\"api|web\"}[30m]))";
        assertEquals(2, measure(query, HALF_HOUR).size());
        fails("metric labels", () -> measure(query + " + " + query, HALF_HOUR));
        fails("metric labels", () -> measure("count_over_time({service_name=\"api\"} | json [30m])", HALF_HOUR));
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "{service_name=~\".+\"} |= \"error\"",
        "{detected_level=~\".+\"} |= \"error\"",
        "{service_name=~\".+\", region!=\"us\"} |= \"error\"",
        "{service_name=~\".+\"} | json | status=\"500\"",
        "{service_name=~\".+\"} | logfmt | duration > 100ms",
        "{service_name=~\".+\"} | label_format text=\"{{ __line__ }}\" | text=~\".*error.*\""
    })
    void refusesAWideSearch(String query) {
        Instant end = T0.plus(Duration.ofHours(48));
        fails("24 hours", () -> search(query, end, 100, false));
        fails("24 hours", () -> measure("sum(count_over_time(" + query + "[48h]))", end));
    }

    @Test
    void refusesAWideSearchAfterUnwrap() {
        fails("24 hours", () -> measure("sum_over_time({service_name=~\".+\"} | json | unwrap latency | __error__=\"\" [48h])",
            T0.plus(Duration.ofHours(48))));
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "{service_name=\"api\"} |= \"error\"",
        "{detected_level=\"error\"} |= \"error\"",
        "{region=\"eu\"} |= \"error\"",
        "{service_name=~\".+\"} | json",
        "{service_name=\"api\"} | json | status!=\"500\"",
        "{service_name=~\".+\"} | label_format svc=service_name | svc=\"api\""
    })
    void allowsANarrowSearch(String query) {
        assertFalse(search(query, T0.plus(Duration.ofHours(48)), 100, false).entries().isEmpty());
    }
}
