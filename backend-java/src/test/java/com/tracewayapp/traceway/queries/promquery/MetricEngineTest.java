package com.tracewayapp.traceway.queries.promquery;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.tracewayapp.traceway.queries.QueryError;
import com.tracewayapp.traceway.queries.promql.engine.Interruption;
import com.tracewayapp.traceway.queries.promql.engine.QueryValue;
import com.tracewayapp.traceway.queries.promql.engine.Sample;
import com.tracewayapp.traceway.queries.promql.histogram.Bucket;
import com.tracewayapp.traceway.queries.promql.histogram.FloatHistogram;
import com.tracewayapp.traceway.queries.promql.labels.Labels;
import com.tracewayapp.traceway.queries.promql.labels.Matcher;
import com.tracewayapp.traceway.telemetry.histogram.Histogram;
import java.time.Duration;
import java.time.Instant;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.IntToDoubleFunction;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

/** The cases of Go's engine_test.go, engine_review_test.go and storage_review_test.go. */
class MetricEngineTest {
    private static final Instant T0 = Instant.parse("2026-12-01T12:00:00Z");
    private static final Set<String> COUNTERS = Set.of("http.server.requests");

    private final MemoryMetricStore store = new MemoryMetricStore();
    private ReadLimits limits = ReadLimits.DEFAULT;

    /** An hour of samples ten seconds apart. */
    private static PointSeries series(String name, Map<String, String> tags, IntToDoubleFunction value) {
        return new PointSeries(name, tags, IntStream.rangeClosed(0, 360).mapToLong(i -> after(i * 10L).toEpochMilli()).toArray(),
            IntStream.rangeClosed(0, 360).mapToDouble(value).toArray());
    }

    private static PointSeries counter(String name, Map<String, String> tags, double perSecond) {
        return series(name, tags, i -> i * 10 * perSecond);
    }

    private static PointSeries gauge(String name, Map<String, String> tags, double value) {
        return series(name, tags, i -> value);
    }

    private static Instant after(long seconds) {
        return T0.plusSeconds(seconds);
    }

    private static Instant minutes(long minutes) {
        return after(minutes * 60);
    }

    private static PromRequest request(String query, Instant start, Instant end, Duration step, Map<String, String> filters) {
        return new PromRequest(new UUID(0, 0), query, null, start, end, step, filters, COUNTERS, false, null, null);
    }

    private PromResult run(PromRequest request) {
        return new MetricEngine(store, limits).run(request);
    }

    private List<Sample> instant(String query, Instant at) {
        return instant(query, at, Map.of());
    }

    private List<Sample> instant(String query, Instant at, Map<String, String> filters) {
        QueryValue.Vector vector = (QueryValue.Vector) run(request(query, at, at, null, filters)).value();
        return vector.samples().stream().sorted(Comparator.comparing(Sample::metric)).toList();
    }

    private double single(String query, Instant at) {
        List<Sample> vector = instant(query, at);
        assertEquals(1, vector.size(), () -> query + ": " + vector);
        return vector.getFirst().value();
    }

    private MetricLookup lookup(String... selectors) {
        return new MetricLookup(new UUID(0, 0), Arrays.stream(selectors).map(PromQuery::parseSelector).toList(), T0, minutes(60), null);
    }

    private MetricEngine engine() {
        return new MetricEngine(store, limits);
    }

    private static QueryError.Type failure(Runnable query) {
        return assertThrows(QueryError.class, query::run).type();
    }

    @Test
    void rateOfAnEscapedCounterName() {
        store.with(counter("http.server.requests", Map.of("host.name", "a"), 2), counter("http.server.requests", Map.of("host.name", "b"), 3));
        List<Sample> v = instant("sum by (host_name) (rate(http_server_requests[5m]))", minutes(30));
        assertEquals(2, v.size());
        assertEquals("a", v.get(0).metric().get("host_name"));
        assertEquals(2, v.get(0).value(), 1e-6);
        assertEquals(3, v.get(1).value(), 1e-6);

        v = instant("sum by (\"host.name\") (rate({\"http.server.requests\"}[5m]))", minutes(30));
        assertEquals("b", v.get(1).metric().get("host.name"));
        assertEquals(3, v.get(1).value(), 1e-6);

        v = instant("http_server_requests{host_name=\"b\"}", minutes(30));
        assertEquals(Labels.of("__name__", "http_server_requests", "host_name", "b"), v.getFirst().metric());
        assertEquals(List.of(new PointRead.TagFilter("host_name", "b")), store.pointReads.getLast().filters());
    }

    @Test
    void negativeNameMatcherExcludesBothSpellings() {
        store.with(gauge("system.cpu.utilization", Map.of(), 1), gauge("system.memory.utilization", Map.of(), 2));
        List<Sample> v = instant("{__name__=~\"system.*\", __name__!=\"system_cpu_utilization\"}", minutes(1));
        assertEquals(1, v.size());
        assertEquals("system.memory.utilization", v.getFirst().metric().metricName());
    }

    @Test
    void tagFiltersAreAddedToEverySelector() {
        store.with(gauge("queue.depth", Map.of("server_name", "a", "account", "one"), 5),
            gauge("queue.depth", Map.of("server_name", "b", "account", "two"), 7));
        assertEquals(5, instant("sum(queue_depth)", minutes(1), Map.of("account", "one")).getFirst().value());
        assertTrue(instant("sum(queue_depth{account=\"two\"})", minutes(1), Map.of("account", "one")).isEmpty());
        assertEquals(QueryError.Type.BAD_DATA, failure(() -> instant("{s=\"1\"}", minutes(1), Map.of("__name__", "b"))));
    }

    @Test
    void bothSpellingsOfATagInOneQuery() {
        store.with(counter("http.server.requests", Map.of("host.name", "a"), 2), counter("http.server.requests", Map.of("host.name", "b"), 3));
        List<Sample> v = instant("sum by (host_name) (rate(http_server_requests[5m]))", minutes(30), Map.of("host.name", "b"));
        assertEquals(1, v.size());
        assertEquals("b", v.getFirst().metric().get("host_name"));
        assertEquals(3, v.getFirst().value(), 1e-6);
        assertEquals(2, single("sum by (host_name) (rate(http_server_requests{host_name=~\"a|b\", \"host.name\"=\"a\"}[5m]))", minutes(30)), 1e-6);
    }

    private static Histogram observed(int n, IntToDoubleFunction value) {
        Histogram h = new Histogram();
        IntStream.rangeClosed(1, n).forEach(i -> h.observe(value.applyAsDouble(i), 1));
        return h;
    }

    private void histogramPerMinute(int minutes, String name, Map<String, String> tags, int n, IntToDoubleFunction value) {
        for (int m = 0; m < minutes; m++) {
            store.histograms.add(new MemoryMetricStore.HistogramRow(name, tags, minutes(m), observed(n, value)));
        }
    }

    @Test
    void histogramQuantileOfADistribution() {
        histogramPerMinute(30, "browser.web_vital.lcp", Map.of("browser.name", "Chrome"), 100, i -> i * 10);
        assertEquals(500, single("histogram_quantile(0.5, sum(rate(browser_web_vital_lcp[10m])))", minutes(20)), 50);
        FloatHistogram total = instant("sum(increase(browser_web_vital_lcp{browser_name=\"Chrome\"}[10m]))", minutes(20)).getFirst().histogram();
        assertEquals(1000, total.count(), 150);
    }

    @Test
    void aHistogramIsChargedByItsSize() {
        limits = new ReadLimits(200, 100_000);
        histogramPerMinute(30, "browser.web_vital.lcp", Map.of(), 100, i -> i * 10);
        QueryError error = assertThrows(QueryError.class, () -> run(request("browser_web_vital_lcp[30m]", null, minutes(30), null, null)));
        assertEquals(QueryError.Type.EXECUTION, error.type());
        assertEquals("expanding series: the query reads more than 200 samples; shorten the range, raise the step or add label matchers",
            error.getMessage());
    }

    @Test
    void aLongHistogramReadKeepsToTheIntervalsAGroupMayHold() {
        histogramPerMinute(1, "browser.web_vital.lcp", Map.of(), 1, i -> 10);
        run(request("sum(rate(browser_web_vital_lcp[5m]))", T0, T0.plus(Duration.ofHours(72)), Duration.ofMinutes(1), null));
        assertFalse(store.histogramReads.isEmpty());
        for (HistogramRead read : store.histogramReads) {
            assertTrue(Duration.between(read.from(), read.to()).toMinutes() / read.intervalMinutes() + 1 <= 2000);
        }
    }

    @Test
    void aHistogramMatcherFindsEitherSpellingOfATag() {
        histogramPerMinute(10, "lat", Map.of("host.name", "a", "host_name", "", "region", "x"), 1, i -> 10);
        histogramPerMinute(10, "lat", Map.of("host.name", "", "host_name", "a", "region", "y"), 1, i -> 10);
        assertTrue(instant("sum(increase(lat{host_name=\"a\"}[10m]))", minutes(10)).getFirst().histogram().count() >= 15);
    }

    @Test
    void aNegatedSubqueryReadsTheOppositeExtreme() {
        store.with(series("queue.depth", Map.of(), i -> 1 + 4 * (i % 2)));
        store.kept = Resolution.MINUTE;
        assertEquals(-1, single("max_over_time((-queue_depth)[30m:1m])", minutes(40)));
        assertEquals(1, single("min_over_time((-(-queue_depth))[30m:1m])", minutes(40)));
        assertEquals(5, single("max_over_time(queue_depth[30m:1m])", minutes(40)));
    }

    @Test
    void seriesThatShowTheSameLabelsAreReadAsOne() {
        store.with(gauge("queue.depth", Map.of("zone", ""), 1), gauge("queue.depth", Map.of(), 3),
            gauge("queue.depth", Map.of("__name__", "other", "zone", "eu"), 7),
            counter("http.server.requests", Map.of("zone", ""), 2), counter("http.server.requests", Map.of(), 3));
        List<Sample> v = instant("queue_depth", minutes(30));
        assertEquals(2, v.size());
        assertEquals(Labels.of("__name__", "queue_depth"), v.get(0).metric());
        assertEquals(2, v.get(0).value());
        assertEquals(Labels.of("__name__", "queue_depth", "zone", "eu"), v.get(1).metric());
        assertEquals(5, single("rate(http_server_requests[5m])", minutes(30)), 1e-6);

        PromRequest stored = new PromRequest(new UUID(0, 0), "http_server_requests", null, null, minutes(30), null, null, COUNTERS, true, null, null);
        assertTrue(assertThrows(QueryError.class, () -> run(stored)).getMessage().contains("multiple counters map to the same PromQL labels"));
    }

    @Test
    void histogramsThatShowTheSameLabelsAddUp() {
        histogramPerMinute(10, "lat", Map.of("host.name", "a", "host_name", ""), 1, i -> 10);
        histogramPerMinute(10, "lat", Map.of("host.name", "", "host_name", "a"), 1, i -> 10);
        List<Sample> v = instant("increase(lat{host_name=\"a\"}[10m])", minutes(10));
        assertEquals(1, v.size());
        assertTrue(v.getFirst().histogram().count() >= 15);
    }

    @Test
    void nativeHistogramBucketsMatchTheStoredScale() {
        Histogram h = new Histogram();
        h.observe(3, 1);
        h.observe(3.1, 1);
        h.observe(100, 2);
        h.observe(0, 1);
        FloatHistogram nativeForm = NativeHistograms.of(h);
        nativeForm.validate();
        assertEquals(5, nativeForm.count());
        assertEquals(1, nativeForm.zeroCount());
        List<Bucket> full = nativeForm.positive().stream().filter(b -> b.count() == 2).toList();
        assertTrue(full.stream().anyMatch(b -> b.lower() < 100 && 100 <= b.upper()), full::toString);
    }

    @Test
    void queryErrorsAreTyped() {
        for (int i = 0; i <= ReadLimits.METRICS_PER_SELECTOR; i++) {
            store.with(gauge("m" + i, Map.of("job", "x"), 1));
        }
        assertEquals(QueryError.Type.BAD_DATA, failure(() -> instant("sum(", T0)));
        assertEquals(QueryError.Type.EXECUTION, failure(() -> instant("{job=\"x\"}", T0)));
        assertEquals(QueryError.Type.EXECUTION, failure(() -> instant("m1 + on(job) {job=\"x\"}", T0)));
        assertEquals("expanding series: the selector {job=\"x\"} matches 201 metrics; select at most 200 by naming the metric",
            assertThrows(QueryError.class, () -> instant("{job=\"x\"}", T0)).getMessage());
        assertEquals(QueryError.Type.BAD_DATA, failure(() -> run(request("m1[5m]", T0, T0, Duration.ofMinutes(1), null))));
        Interruption canceled = Interruption.after(Duration.ofMinutes(1));
        canceled.cancel();
        assertEquals(QueryError.Type.CANCELED, failure(() -> run(
            new PromRequest(new UUID(0, 0), "m1", null, T0, T0, null, null, COUNTERS, false, null, canceled))));
        assertEquals("the query timed out after 30s; shorten the range or add label matchers", assertThrows(QueryError.class, () -> run(
            new PromRequest(new UUID(0, 0), "m1", null, T0, T0, null, null, COUNTERS, false, null, Interruption.after(Duration.ZERO)))).getMessage());
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = """
        up                         | 0    | RAW
        up                         | 15   | RAW
        up                         | 300  | MINUTE
        up                         | 7200 | HOUR
        rate(up[5m])               | 3600 | MINUTE
        rate(up[1m])               | 3600 | RAW
        avg_over_time(up[30d])     | 0    | HOUR
        avg_over_time(up[90d])     | 0    | DAY
        rate(up[5m])               | 0    | RAW
        rate(up[2h])               | 0    | MINUTE
        max_over_time(up[10m:])    | 3600 | MINUTE
        count_over_time(up[1h])    | 3600 | RAW
        sum(sum_over_time(up[1d])) | 0    | RAW
        """)
    void readPlanPicksTheCoarsestStepThatKeepsRangesFull(String query, long step, Resolution want) {
        long t = T0.toEpochMilli();
        ReadPlan plan = ReadPlan.of(store, PromQuery.parse(query), t, t, step * 1000, MetricEngine.DEFAULT_LOOKBACK);
        assertEquals(want, plan.resolution());
        assertEquals(Math.max(MetricEngine.DEFAULT_LOOKBACK, 2 * want.millis()), plan.lookback());
    }

    @Test
    void aCoarserStoreWidensTheLookbackAndSaysWhy() {
        store.kept = Resolution.HOUR;
        long t = T0.toEpochMilli();
        ReadPlan plan = ReadPlan.of(store, PromQuery.parse("rate(up[5m])"), t, t, 60_000, MetricEngine.DEFAULT_LOOKBACK);
        assertEquals(Resolution.HOUR, plan.resolution());
        assertEquals(Duration.ofHours(2).toMillis(), plan.lookback());
        assertEquals(List.of("Samples this old are only kept at 1h0m0s resolution."
            + " Range selectors shorter than 2h0m0s find too few samples; widen them."), plan.notes());
    }

    @Test
    void earliestReadFollowsOffsetsAndAtModifiers() {
        long t = T0.toEpochMilli();
        assertTrue(ReadPlan.span(PromQuery.parse("max_over_time(rate(up[5m])[1h:] @ 1000)"), t, t, 0, 300_000).start()
            <= 1_000_000 - 3_900_000 + 1000);
        assertTrue(ReadPlan.span(PromQuery.parse("max_over_time((up offset 20d)[1h:] offset 20d)"), t, t, 0, 300_000).start()
            <= t - Duration.ofDays(40).plusHours(1).toMillis());
    }

    @Test
    void rangeQueryReadsRollupsForLongSteps() {
        store.with(gauge("queue.depth", Map.of(), 4));
        PromResult result = run(request("max_over_time(queue_depth[20m])", minutes(20), minutes(60), Duration.ofMinutes(10), null));
        QueryValue.Matrix matrix = (QueryValue.Matrix) result.value();
        assertEquals(5, matrix.series().getFirst().floats().size());
        assertEquals(4, matrix.series().getFirst().floats().value(0));
        assertEquals(Duration.ofMinutes(1), result.step());
        assertEquals(Resolution.MINUTE, store.pointReads.getFirst().resolution());
        assertEquals(PointRead.Pick.MAX, store.pointReads.getFirst().pick());
    }

    @Test
    void seriesAndLabels() {
        store.with(gauge("queue.depth", Map.of("server_name", "a"), 1), gauge("queue.depth", Map.of("server_name", "b"), 1),
            gauge("cpu", Map.of("host.name", "h"), 1));
        assertEquals(List.of("cpu", "queue.depth"), engine().labelValues(lookup(), "__name__").values());
        assertEquals(List.of("__name__", "host.name", "server_name"), engine().labelNames(lookup()).values());
        assertEquals(List.of("h"), engine().labelValues(lookup(), "host_name").values());
        List<Labels> series = engine().series(lookup("queue_depth")).values();
        assertEquals(List.of("a", "b"), series.stream().map(l -> l.get("server_name")).toList());
    }

    @Test
    void aLookupPastTheSeriesLimitIsCutShortWithAWarning() {
        limits = new ReadLimits(5_000_000, 2);
        for (String server : List.of("a", "b", "c", "d")) {
            store.with(gauge("queue.depth", Map.of("server_name", server), 1));
        }
        MetricLookup.Answer<String> values = engine().labelValues(lookup(), "server_name");
        assertEquals(List.of("a", "b"), values.values());
        assertEquals(List.of("PromQL warning: more than 2 series match; the answer covers the first 2"), values.warnings());
        values = engine().labelValues(lookup("queue_depth{server_name=~\"d\"}"), "server_name");
        assertEquals(1, values.warnings().size());
        assertTrue(values.warnings().getFirst().contains("stopped after 2 series"));
    }

    @Test
    void theLookupCapHoldsAcrossSelectors() {
        limits = new ReadLimits(5_000_000, 2);
        store.with(gauge("a", Map.of("s", "1"), 1), gauge("a", Map.of("s", "2"), 1), gauge("b", Map.of("s", "1"), 1), gauge("b", Map.of("s", "2"), 1));
        MetricLookup.Answer<Labels> series = engine().series(lookup("a", "b", "a"));
        assertEquals(List.of("a", "a"), series.values().stream().map(Labels::metricName).toList());
        assertEquals(1, series.warnings().size());
        series = engine().series(lookup("a", "a"));
        assertEquals(2, series.values().size());
        assertTrue(series.warnings().isEmpty());
        List<List<Matcher>> many = Collections.nCopies(PromQuery.MAX_MATCH_SELECTORS + 1, PromQuery.parseSelector("a"));
        assertEquals("101 match[] selectors were sent; send at most 100", assertThrows(QueryError.class,
            () -> engine().series(new MetricLookup(new UUID(0, 0), many, T0, T0, null))).getMessage());
    }

    @Test
    void aStoredNameWinsOverOneThatOnlyEscapesToIt() {
        store.with(gauge("a.b", Map.of(), 1), gauge("a_b", Map.of(), 2));
        assertEquals(2, single("a_b", minutes(1)));
        assertEquals(1, single("{\"a.b\"}", minutes(1)));
    }

    @Test
    void aTagSpelledLikeTheLabelWinsOverOneThatEscapesToIt() {
        store.with(gauge("m", Map.of("host.name", "dot", "host_name", "under"), 1));
        assertEquals(1, instant("m{host_name=\"under\"}", minutes(1)).size());
        assertEquals(0, instant("m{host_name=\"dot\"}", minutes(1)).size());
    }

    @Test
    void countingFunctionsCountStoredSamples() {
        store.with(gauge("queue.depth", Map.of(), 2));
        assertEquals(60, single("count_over_time(queue_depth[10m])", minutes(30)));
        assertEquals(120, single("sum_over_time(queue_depth[10m])", minutes(30)));
    }

    @Test
    void anInstantQueryWithoutAStartPlansFromItsTime() {
        store.with(counter("x", Map.of(), 1));
        assertEquals(1, ((QueryValue.Vector) run(request("rate(x[5m])", null, minutes(30), null, null)).value()).samples().size());
        assertEquals(1, store.oldestAsked.size());
        assertFalse(store.oldestAsked.getFirst().isBefore(T0));
    }

    @Test
    void theLookbackReachesTheReadPlan() {
        Instant at = T0.plus(Duration.ofHours(100));
        run(new PromRequest(new UUID(0, 0), "x", null, at, at, null, null, null, false, Duration.ofHours(72), null));
        assertFalse(store.oldestAsked.getFirst().isAfter(at.minus(Duration.ofHours(72)).plusMillis(1)));
    }

    @Test
    void labelReplaceTextIsNotALabelName() {
        store.with(gauge("m", Map.of("host.name", "h"), 1));
        Labels labels = instant("label_replace(m, \"dst\", \"host_name\", \"src\", \"\")", minutes(1)).getFirst().metric();
        assertEquals("h", labels.get("host.name"));
        assertEquals("host_name", labels.get("dst"));
        labels = instant("label_replace(m, \"dst\", \"$1\", \"host_name\", \"(.*)\")", minutes(1)).getFirst().metric();
        assertEquals("h", labels.get("host_name"));
        assertEquals("h", labels.get("dst"));
    }

    @Test
    void histogramGroupsKeepExactTagValues() {
        for (Map<String, String> tags : List.of(Map.of("a", "(empty)"), Map.of("a", "x | ", "b", "y"), Map.of("a", "x", "b", " | y"))) {
            histogramPerMinute(10, "lat", tags, 1, i -> 10);
        }
        assertEquals(Set.of("(empty)/", "x | /y", "x/ | y"), Set.copyOf(instant("increase(lat[10m])", minutes(10)).stream()
            .map(s -> s.metric().get("a") + "/" + s.metric().get("b")).toList()));
    }

    @ParameterizedTest
    @ValueSource(strings = {"increase(lat{host=~\"tar.*\"}[10m])", "increase(lat{host!~\"busy-.*\"}[10m])",
        "increase(lat{host!=\"busy-1\", host!=\"busy-2\"}[10m])"})
    void histogramMatchersApplyBeforeTheBusiestGroupsAreChosen(String query) {
        store.maxGroups = 1;
        histogramPerMinute(10, "lat", Map.of("host", "busy-1"), 30, i -> 10);
        histogramPerMinute(10, "lat", Map.of("host", "busy-2"), 20, i -> 10);
        histogramPerMinute(10, "lat", Map.of("host", "target"), 10, i -> 10);
        List<Sample> v = instant(query, minutes(10));
        assertEquals(1, v.size());
        assertEquals("target", v.getFirst().metric().get("host"));
    }

    @Test
    void droppedSeriesAreChargedToTheReadBudget() {
        for (String zone : List.of("keep", "drop-1", "drop-2", "drop-3")) {
            store.with(gauge("a", Map.of("zone", zone), 1));
        }
        store.with(gauge("b", Map.of(), 1));
        instant("count(b)", minutes(30));
        int samples = store.points(null, store.pointReads.getFirst(), null).getFirst().times().length;
        assertTrue(samples > 0);
        limits = new ReadLimits(samples * 4 + samples / 2, 100_000);
        assertEquals(QueryError.Type.EXECUTION, failure(() -> instant("count(a{zone=~\"keep\"}) + count(b)", minutes(30))));
    }

    @Test
    void joinedCountersKeepEachOnesReset() {
        store.with(series("http.server.requests", Map.of("zone", ""), i -> i < 180 ? 1000 + i * 10 : (i - 180) * 10),
            series("http.server.requests", Map.of(), i -> i * 20));
        assertEquals(3, single("rate(http_server_requests[10m])", minutes(35)), 0.02);
    }

    @Test
    void pointNamesAreLookedUpWhereTheReadStarts() {
        store.timedNames = true;
        store.kept = Resolution.HOUR;
        store.with(new PointSeries("queue.depth", Map.of(), new long[] {minutes(10).toEpochMilli()}, new double[] {4}));
        assertEquals(4, single("queue_depth", minutes(150)));
    }

    @Test
    void aDeeplyNestedQueryRuns() {
        String query = "(".repeat(8000) + "1" + ")".repeat(8000);
        assertNotNull(run(request(query, T0, T0, null, null)).value());
        assertNotNull(run(request("-".repeat(16000) + "1", T0, T0, null, null)).value());
    }
}
