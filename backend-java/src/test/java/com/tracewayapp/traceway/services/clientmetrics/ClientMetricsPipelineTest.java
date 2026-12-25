package com.tracewayapp.traceway.services.clientmetrics;

import com.tracewayapp.traceway.models.clientmetrics.GuardEntry;
import com.tracewayapp.traceway.models.telemetry.HistogramCell;
import com.tracewayapp.traceway.models.telemetry.MetricExemplar;
import com.tracewayapp.traceway.models.telemetry.MetricPoint;
import com.tracewayapp.traceway.models.telemetry.MetricSeriesSet;
import com.tracewayapp.traceway.models.telemetry.histogram.Histogram;
import io.opentelemetry.proto.collector.metrics.v1.ExportMetricsServiceRequest;
import io.opentelemetry.proto.common.v1.AnyValue;
import io.opentelemetry.proto.common.v1.KeyValue;
import io.opentelemetry.proto.metrics.v1.AggregationTemporality;
import io.opentelemetry.proto.metrics.v1.Exemplar;
import io.opentelemetry.proto.metrics.v1.ExponentialHistogramDataPoint;
import io.opentelemetry.proto.metrics.v1.NumberDataPoint;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;
import java.util.stream.Collectors;
import java.util.stream.DoubleStream;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ClientMetricsPipelineTest {
    private static final String LCP = "browser.web_vital.lcp";
    private static final Client NOBODY = new Client("", "");
    private static final Map<String, String> BROWSER = Map.of("service.name", "shop", "service.version", "4.2.0", "os.name",
            "Android", "browser.name", "Chrome", "device.form_factor", "phone", "traceway.metrics", "aggregated",
            "traceway.sample_rate", "1");

    private static final class MemorySink implements MetricSink {
        private final List<HistogramCell> histograms = new ArrayList<>();
        private final List<MetricPoint> points = new ArrayList<>();
        private final List<MetricExemplar> exemplars = new ArrayList<>();
        private boolean failing;

        @Override
        public void writeHistograms(List<HistogramCell> cells) {
            if (failing) {
                throw new IllegalStateException("storage down");
            }
            histograms.addAll(cells);
        }

        @Override
        public void writePoints(List<MetricPoint> batch) {
            points.addAll(batch);
        }

        @Override
        public void writeExemplars(List<MetricExemplar> batch) {
            exemplars.addAll(batch);
        }

        Histogram histogram(String name) {
            Histogram merged = new Histogram();
            histograms.stream().filter(cell -> cell.name().equals(name)).forEach(cell -> merged.merge(cell.histogram()));
            return merged;
        }

        double sum(String name) {
            return points.stream().filter(p -> p.name().equals(name)).mapToDouble(MetricPoint::value).sum();
        }

        Set<String> histogramDims(String name, String key) {
            return histograms.stream().filter(cell -> cell.name().equals(name)).map(cell -> cell.dims().getOrDefault(key, ""))
                    .collect(Collectors.toSet());
        }
    }

    private static final class MemoryStore implements GuardStore {
        private final Set<GuardEntry> entries = new HashSet<>();
        private long pruned;

        @Override
        public void save(List<GuardEntry> admitted) {
            entries.addAll(admitted);
        }

        @Override
        public List<GuardEntry> load(long day, Instant since) {
            return entries.stream().filter(entry -> entry.day() == 0 || entry.day() == day).toList();
        }

        @Override
        public void prune(long beforeDay) {
            pruned = beforeDay;
        }
    }

    private final MemorySink sink = new MemorySink();
    private final ClientMetricsPipeline pipeline = new ClientMetricsPipeline(sink, PipelineConfig.defaults());
    private final UUID project = UUID.randomUUID();
    private final Instant now = Instant.now();

    private static List<KeyValue> attributes(Map<String, String> values) {
        return values.entrySet().stream().map(e -> KeyValue.newBuilder().setKey(e.getKey())
                .setValue(AnyValue.newBuilder().setStringValue(e.getValue())).build()).toList();
    }

    private static long nanos(Instant at) {
        return at.toEpochMilli() * 1_000_000;
    }

    private io.opentelemetry.proto.metrics.v1.Metric counter(String name, Map<String, String> attributes, double n) {
        var metric = io.opentelemetry.proto.metrics.v1.Metric.newBuilder().setName(name);
        metric.getSumBuilder().setIsMonotonic(true).setAggregationTemporality(AggregationTemporality.AGGREGATION_TEMPORALITY_DELTA)
                .addDataPoints(NumberDataPoint.newBuilder().addAllAttributes(attributes(attributes)).setTimeUnixNano(nanos(now)).setAsDouble(n));
        return metric.build();
    }

    private io.opentelemetry.proto.metrics.v1.Metric values(String name, Map<String, String> attributes, double... values) {
        return values(name, attributes, now, List.of(), values);
    }

    private static io.opentelemetry.proto.metrics.v1.Metric values(String name, Map<String, String> attributes, Instant at,
            List<Exemplar> exemplars, double... values) {
        Histogram h = new Histogram();
        DoubleStream.of(values).forEach(value -> h.observe(value, 1));
        var point = ExponentialHistogramDataPoint.newBuilder().addAllAttributes(attributes(attributes)).setTimeUnixNano(nanos(at))
                .setScale(3).setCount((long) h.count()).setSum(h.sum()).setMin(h.min()).setMax(h.max())
                .setZeroCount((long) h.zero()).addAllExemplars(exemplars);
        int first = h.buckets().keySet().stream().min(Integer::compare).orElseThrow();
        int last = h.buckets().keySet().stream().max(Integer::compare).orElseThrow();
        point.getPositiveBuilder().setOffset(first);
        for (int i = first; i <= last; i++) {
            point.getPositiveBuilder().addBucketCounts(h.buckets().getOrDefault(i, 0.0).longValue());
        }
        var metric = io.opentelemetry.proto.metrics.v1.Metric.newBuilder().setName(name);
        metric.getExponentialHistogramBuilder().setAggregationTemporality(AggregationTemporality.AGGREGATION_TEMPORALITY_DELTA)
                .addDataPoints(point);
        return metric.build();
    }

    private static ExportMetricsServiceRequest payload(Map<String, String> resource, io.opentelemetry.proto.metrics.v1.Metric... metrics) {
        var request = ExportMetricsServiceRequest.newBuilder();
        var batch = request.addResourceMetricsBuilder();
        batch.getResourceBuilder().addAllAttributes(attributes(resource));
        batch.addScopeMetricsBuilder().addAllMetrics(List.of(metrics));
        return request.build();
    }

    private static Map<String, String> with(Map<String, String> extra) {
        Map<String, String> resource = new HashMap<>(BROWSER);
        resource.putAll(extra);
        return resource;
    }

    private IngestResult send(ClientMetricsPipeline target, Client client, Map<String, String> resource,
            io.opentelemetry.proto.metrics.v1.Metric... metrics) {
        return target.ingest(project, payload(resource, metrics), client, now);
    }

    private IngestResult send(io.opentelemetry.proto.metrics.v1.Metric... metrics) {
        return send(pipeline, NOBODY, BROWSER, metrics);
    }

    private long dropped(DropReason reason) {
        return pipeline.snapshot().dropped().get(reason.key());
    }

    @Test
    void manyClientsBecomeOneCell() {
        for (int i = 0; i < 500; i++) {
            assertEquals(new IngestResult(2, 0), send(pipeline, new Client("10.0." + i / 250 + "." + i % 250, ""), BROWSER,
                    values(LCP, Map.of("url.path", "/orders/:id", "rating", "good", "navigation_type", "navigate"), 1000 + i),
                    counter("browser.page_view", Map.of("url.path", "/orders/:id"), 3)));
        }
        assertEquals(2, pipeline.snapshot().cells());
        pipeline.flush();
        assertEquals(1, sink.histograms.size());
        assertEquals(500, sink.histogram(LCP).count());
        assertEquals(1375, sink.histogram(LCP).quantile(0.75), 1375 * 0.05);
        assertEquals(1500, sink.sum("browser.page_view"));
        assertEquals(Map.of("service.version", "4.2.0", "server_name", "shop", "rating", "good", "url.path", "/orders/:id",
                "navigation_type", "navigate", "os.name", "Android", "browser.name", "Chrome", "device.form_factor", "phone"),
                sink.histograms.getFirst().dims());
    }

    @Test
    void refusesWhatAForgedClientCouldSend() {
        IngestResult result = send(
                values(LCP, Map.of("url.path", "/orders/8841/items/3f2b8c1e-9a4d-4c7e-8b1a-2d3e4f5a6b7c", "rating", "excellent",
                        "session.id", "abc", "user.id", "42"), 10_800_000),
                values("browser.made_up", Map.of(), 1),
                values("browser.page_view", Map.of("url.path", "/"), 1));
        assertEquals(new IngestResult(1, 2), result);
        pipeline.flush();
        HistogramCell cell = sink.histograms.getFirst();
        assertEquals("/orders/:id/items/:id", cell.dims().get("url.path"));
        assertEquals(Guard.OTHER, cell.dims().get("rating"));
        assertFalse(cell.dims().containsKey("session.id") || cell.dims().containsKey("user.id"));
        assertEquals(120_000, cell.histogram().max());
        assertEquals(1, dropped(DropReason.UNKNOWN_METRIC));
        assertEquals(1, dropped(DropReason.UNSUPPORTED));
    }

    @Test
    void foldsValuesPastTheDimensionCap() {
        for (int i = 0; i < 260; i++) {
            send(values("browser.route_timing.duration",
                    Map.of("url.path", "/page-" + (char) ('a' + i / 26) + (char) ('a' + i % 26) + "/x"), 100));
        }
        pipeline.flush();
        Map<String, Double> paths = sink.histograms.stream().collect(Collectors.groupingBy(cell -> cell.dims().get("url.path"),
                Collectors.summingDouble(cell -> cell.histogram().count())));
        assertEquals(201, paths.size());
        assertEquals(60, paths.get(Guard.OTHER));
        assertEquals(60, pipeline.snapshot().foldedDimensions());
    }

    @Test
    void foldsTheViewFirstPastTheSeriesBudget() {
        ClientMetricsPipeline small = new ClientMetricsPipeline(sink, PipelineConfig.defaults().withCaps(10, 6000));
        for (int i = 0; i < 40; i++) {
            send(small, NOBODY, Map.of("service.version", "1." + i % 4),
                    values("browser.route_timing.duration", Map.of("url.path", "/view-" + i + "-x"), 100));
        }
        small.flush();
        Set<Map<String, String>> series = sink.histograms.stream().map(HistogramCell::dims).collect(Collectors.toSet());
        assertTrue(series.size() <= 14, series.size() + " series");
        assertEquals(40, sink.histogram("browser.route_timing.duration").count());

        for (int i = 0; i < 200; i++) {
            send(small, NOBODY, Map.of("service.version", "9." + i % 50, "os.major", "" + i % 30, "browser.major", "" + i % 60),
                    values("browser.route_timing.duration", Map.of("url.path", "/z-" + i + "-x"), 100));
        }
        small.flush();
        assertTrue(small.snapshot().dropped().get("cardinality") > 0);
        assertTrue(sink.histograms.stream().map(HistogramCell::dims).distinct().count() <= 20);
    }

    @Test
    void limitsCustomMetrics() {
        for (int i = 0; i < 55; i++) {
            send(values("checkout.step_" + i, Map.of("a", "1", "b", "2", "c", "3"), 5));
        }
        send(values("Bad Name", Map.of(), 5));
        pipeline.flush();
        assertEquals(50, sink.histograms.stream().map(HistogramCell::name).distinct().count());
        assertTrue(sink.histograms.stream().allMatch(cell -> "1".equals(cell.dims().get("a")) && !cell.dims().containsKey("c")));
        assertEquals(6, dropped(DropReason.UNKNOWN_METRIC));
    }

    @Test
    void customMetricCannotRestateServerDimensions() {
        send(pipeline, new Client("", "DE"), with(Map.of("service.version", "1.0.0")), counter("checkout.total",
                Map.of("country", "US", "service.version", "9.9.9", "custom.plan", "pro", "plan", "free"), 1));
        pipeline.flush();
        Map<String, String> tags = sink.points.getFirst().tags();
        assertEquals("DE", tags.get("country"));
        assertEquals("1.0.0", tags.get("service.version"));
        assertEquals("free", tags.get("plan"));
        assertFalse(tags.containsKey("custom.plan"));
    }

    @Test
    void weighsSampledClients() {
        send(pipeline, NOBODY, Map.of("traceway.sample_rate", "0.1"), values("browser.web_vital.inp", Map.of(), 100, 200),
                counter("browser.js_error", Map.of(), 4));
        pipeline.flush();
        assertEquals(20, sink.histogram("browser.web_vital.inp").count(), 1e-9);
        assertEquals(3000, sink.histogram("browser.web_vital.inp").sum(), 1e-6);
        assertEquals(40, sink.sum("browser.js_error"), 1e-9);
    }

    @Test
    void correctsTheDeviceClockAndDropsLateSamples() {
        Instant deviceNow = now.plus(Duration.ofHours(48));
        assertEquals(1, send(pipeline, NOBODY, Map.of("traceway.sent_at", "" + deviceNow.toEpochMilli()), values("app.start.duration",
                Map.of("start_type", "cold"), deviceNow.minus(Duration.ofHours(1)), List.of(), 900)).accepted());
        send(values("app.start.duration", Map.of(), now.minus(Duration.ofHours(100)), List.of(), 900));
        send(values("app.start.duration", Map.of(), now.plus(Duration.ofHours(1)), List.of(), 900));
        pipeline.flush();
        assertEquals(1, sink.histograms.size());
        Duration error = Duration.between(now.minus(Duration.ofHours(1)), sink.histograms.getFirst().recordedAt()).abs();
        assertTrue(error.compareTo(Duration.ofMinutes(1)) <= 0, error.toString());
        assertEquals(2, dropped(DropReason.LATE));
    }

    @Test
    void oneAddressCannotMoveAPercentile() {
        ClientMetricsPipeline capped = new ClientMetricsPipeline(sink, PipelineConfig.defaults().withCaps(5000, 100));
        double[] flood = DoubleStream.generate(() -> 60_000).limit(90).toArray();
        for (int i = 0; i < 20; i++) {
            send(capped, new Client("6.6.6.6", ""), BROWSER, values(LCP, Map.of(), flood));
        }
        for (int i = 0; i < 50; i++) {
            send(capped, new Client("10.1.1." + i, ""), BROWSER, values(LCP, Map.of(), 1000));
        }
        capped.flush();
        assertEquals(140, sink.histogram(LCP).count());
        assertEquals(19, capped.snapshot().dropped().get("rate_limit"));
    }

    @Test
    void dividesTheAddressCapByInstances() {
        int[] instances = {1};
        ClientMetricsPipeline shared = new ClientMetricsPipeline(sink,
                PipelineConfig.defaults().withCaps(5000, 100).sharing(() -> instances[0], null, null));
        for (Map.Entry<String, Integer> expected : Map.of("1.1.1.1", 100, "2.2.2.2", 25).entrySet()) {
            instances[0] = 100 / expected.getValue();
            int accepted = 0;
            for (int i = 0; i < 100; i++) {
                accepted += send(shared, new Client(expected.getKey(), ""), BROWSER, counter("browser.page_view", Map.of(), 1)).accepted();
            }
            assertEquals(expected.getValue(), accepted);
        }
    }

    @Test
    void frameCountsFitTheAddressBudget() {
        Map<String, String> screen = Map.of("screen", "/feed");
        assertEquals(new IngestResult(4, 0), send(pipeline, new Client("10.0.0.1", ""), BROWSER,
                counter("app.frames.slow.total", screen, 36000), counter("app.frames.slow", screen, 120),
                counter("app.frames.frozen.total", screen, 36000), counter("app.frames.frozen", screen, 2)));
        pipeline.flush();
        assertEquals(36000, sink.sum("app.frames.slow.total"));
    }

    @Test
    void memoryCapDropsNewCells() {
        ClientMetricsPipeline small = new ClientMetricsPipeline(sink, PipelineConfig.defaults().withLimits(0, 5, 0));
        for (int i = 0; i < 20; i++) {
            small.ingest(UUID.randomUUID(), payload(BROWSER, values(LCP, Map.of(), 1000)), NOBODY, now);
        }
        assertEquals(5, small.snapshot().cells());
        assertEquals(15, small.snapshot().dropped().get("memory"));
        small.flush();
        assertEquals(5, sink.histograms.size());
        assertEquals(0, small.snapshot().cells());
    }

    @Test
    void eventsOfOlderSdksFeedTheSameCells() {
        Map<String, String> resource = new HashMap<>(Map.of("service.name", "shop", "browser.name", "Firefox"));
        for (int i = 0; i < 10; i++) {
            pipeline.observe(project, new Observation(LCP, 2000, now, resource, Map.of("url.path", "/orders/77")), NOBODY, now);
        }
        pipeline.observe(project, new Observation("browser.page_view", 1, now, resource, Map.of()), NOBODY, now);
        assertNull(resource.get("server_name"));
        pipeline.flush();
        assertEquals(1, sink.histograms.size());
        assertEquals(10, sink.histogram(LCP).count());
        assertEquals("/orders/:id", sink.histograms.getFirst().dims().get("url.path"));
        assertEquals(1, dropped(DropReason.UNKNOWN_METRIC));
    }

    private static Exemplar exemplar(String session, String target) {
        return Exemplar.newBuilder().setAsDouble(9000)
                .addAllFilteredAttributes(attributes(Map.of("session.id", session, "traceway.target", target))).build();
    }

    @Test
    void capsExemplarsPerCell() {
        for (int i = 0; i < 10; i++) {
            send(values(LCP, Map.of("rating", "poor"), now,
                    List.of(exemplar(UUID.randomUUID().toString(), "button#pay" + "x".repeat(200))), 9000));
        }
        send(values(LCP, Map.of("rating", "good"), now, List.of(exemplar("not-a-uuid", "")), 900));
        pipeline.flush();
        assertEquals(3, sink.exemplars.size());
        assertEquals(100, sink.exemplars.getFirst().target().length());
    }

    @Test
    void differencesCumulativeBackendSeries() {
        Histogram cumulative = new Histogram();
        for (double[] step : new double[][] {{10, 20}, {30}, {40, 50}}) {
            DoubleStream.of(step).forEach(value -> cumulative.observe(value, 1));
            Histogram sample = new Histogram();
            sample.merge(cumulative);
            pipeline.addSeries(project, "http.server.request.duration", now, new TreeMap<>(Map.of("http.route", "/api")), sample, true, now);
        }
        pipeline.flush();
        assertEquals(3, sink.histogram("http.server.request.duration").count());
        assertEquals(120, sink.histogram("http.server.request.duration").sum());
    }

    @Test
    void failedFlushIsCounted() {
        sink.failing = true;
        send(values(LCP, Map.of(), 1));
        pipeline.flush();
        assertEquals(1, dropped(DropReason.FLUSH_FAILED));
        assertEquals(0, pipeline.snapshot().cells());
    }

    @Test
    void countsAResentPayloadOnce() {
        var point = values(LCP, Map.of(), 1200, 1300);
        Map<String, String> resend = with(Map.of("traceway.batch_id", "a1b2c3d4e5f60718", "traceway.retry", "true"));
        assertEquals(1, send(pipeline, NOBODY, with(Map.of("traceway.batch_id", "a1b2c3d4e5f60718")), point).accepted());
        assertEquals(new IngestResult(0, 1), send(pipeline, NOBODY, resend, point));
        assertEquals(1, send(pipeline, NOBODY, with(Map.of("traceway.batch_id", "f".repeat(16), "traceway.retry", "true")), point).accepted());
        assertEquals(1, pipeline.ingest(UUID.randomUUID(), payload(resend, point), NOBODY, now).accepted());
        assertEquals(1, pipeline.snapshot().duplicatePayloads());
    }

    @Test
    void countryComesFromTheServerOnly() {
        var point = values(LCP, Map.of("country", "YY"), 1000);
        send(pipeline, new Client("", "DE"), with(Map.of("country", "XX")), point);
        send(pipeline, new Client("", "not a code"), with(Map.of("country", "XX")), point);
        pipeline.flush();
        assertEquals(Set.of("DE", ""), sink.histogramDims(LCP, "country"));
    }

    @Test
    void globalDimensionsAreTwoCappedKeys() {
        for (int i = 0; i < 60; i++) {
            send(pipeline, NOBODY, with(Map.of("custom.plan", "plan-" + i, "custom.arm", "b", "custom.zzz", "ignored",
                    "custom.Bad Key", "x")), values(LCP, Map.of(), 1000));
        }
        pipeline.flush();
        assertEquals(51, sink.histogramDims(LCP, "custom.plan").size());
        assertEquals(Set.of("b"), sink.histogramDims(LCP, "custom.arm"));
        assertEquals(Set.of(""), sink.histogramDims(LCP, "custom.zzz"));
    }

    @Test
    void userMetricsTakeNoPageDimension() {
        send(counter("browser.user", Map.of("url.path", "/checkout", "network.type", "4g"), 2_000_000),
                counter("browser.user.affected", Map.of("issue", "made_up", "url.path", "/checkout"), 1),
                counter("browser.web_vital.attribution", Map.of("vital", "inp", "rating", "poor", "target", "img.hero",
                        "phase", "processing", "url.path", "/checkout"), 1),
                values(LCP, Map.of("target", "img.hero", "script", "x.js"), 1));
        pipeline.flush();
        assertEquals(1, sink.sum("browser.user"));
        for (MetricPoint point : sink.points) {
            if (point.name().startsWith("browser.user")) {
                assertFalse(point.tags().containsKey("url.path") || point.tags().containsKey("network.type"));
            } else {
                assertEquals("img.hero", point.tags().get("target"));
                assertEquals("processing", point.tags().get("phase"));
                assertEquals("/checkout", point.tags().get("url.path"));
            }
        }
        assertFalse(sink.histograms.getFirst().dims().containsKey("target"));
    }

    @Test
    void capsAreSharedAndSurviveARestart() {
        MemoryStore store = new MemoryStore();
        PipelineConfig config = PipelineConfig.defaults().sharing(() -> 1, store, null);
        ClientMetricsPipeline first = new ClientMetricsPipeline(new MemorySink(), config);
        // os.name allows 10 values a day.
        sendSystems(first, 0, 6);
        first.syncState(now);

        MemorySink secondSink = new MemorySink();
        ClientMetricsPipeline second = new ClientMetricsPipeline(secondSink, config);
        second.syncState(now);
        sendSystems(second, 6, 16);
        second.flush();
        assertEquals(Set.of("os-6", "os-7", "os-8", "os-9", Guard.OTHER), secondSink.histogramDims(LCP, "os.name"));
        second.syncState(now);

        MemorySink restartedSink = new MemorySink();
        ClientMetricsPipeline restarted = new ClientMetricsPipeline(restartedSink, config);
        restarted.syncState(now);
        sendSystems(restarted, 0, 3);
        sendSystems(restarted, 40, 42);
        restarted.flush();
        assertEquals(Set.of("os-0", "os-1", "os-2", Guard.OTHER), restartedSink.histogramDims(LCP, "os.name"));

        restarted.syncState(now.plus(Duration.ofDays(1)));
        assertEquals(Guard.day(now), store.pruned);
    }

    private void sendSystems(ClientMetricsPipeline target, int from, int to) {
        for (int i = from; i < to; i++) {
            send(target, NOBODY, with(Map.of("os.name", "os-" + i)), values(LCP, Map.of(), 1000),
                    values("checkout.step_" + i, Map.of("plan", "pro"), 1));
        }
    }

    @Test
    void storedSeriesCountAgainstTheBudget() {
        List<Map<String, String>> stored = new ArrayList<>();
        for (int i = 0; i < 8; i++) {
            stored.add(Map.of("url.path", "/stored-" + i, "service.version", "4.2.0", "os.name", "Android", "browser.name", "Chrome",
                    "device.form_factor", "phone", "server_name", "shop"));
        }
        ClientMetricsPipeline limited = new ClientMetricsPipeline(sink, PipelineConfig.defaults().withCaps(8, 6000)
                .sharing(() -> 1, null, (from, min, limit) -> List.of(new MetricSeriesSet(project, LCP, stored))));
        limited.syncState(now);
        send(limited, NOBODY, BROWSER, values(LCP, Map.of("url.path", "/stored-3"), 1));
        send(limited, NOBODY, BROWSER, values(LCP, Map.of("url.path", "/brand-new"), 1));
        limited.flush();
        assertEquals(Set.of("/stored-3", Guard.OTHER), sink.histogramDims(LCP, "url.path"));
    }
}
