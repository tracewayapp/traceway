package com.tracewayapp.traceway.repositories.telemetry.embedded;

import com.tracewayapp.traceway.app.Parts;
import com.tracewayapp.traceway.config.Storage;
import com.tracewayapp.traceway.controllers.OnEmbeddedStores;
import com.tracewayapp.traceway.controllers.TelemetryDatabase;
import com.tracewayapp.traceway.models.telemetry.DiscoveredMetric;
import com.tracewayapp.traceway.models.telemetry.MetricPoint;
import com.tracewayapp.traceway.models.telemetry.TimePoint;
import com.tracewayapp.traceway.models.telemetry.search.Window;
import com.tracewayapp.traceway.repositories.telemetry.MetricPointRepository;
import com.tracewayapp.traceway.repositories.telemetry.MetricReads;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.TreeMap;
import java.util.UUID;
import java.util.function.ToDoubleFunction;
import java.util.stream.Collectors;
import java.util.stream.DoubleStream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** The scenario of {@code metric_point.repository_duckdb_test.go}, with every aggregation. */
@OnEmbeddedStores
class EmbeddedMetricReadsTest {
    private static final UUID PROJECT = UUID.randomUUID();
    private static final Instant NOON = Instant.parse("2026-06-01T12:00:00Z");
    private static final Window WINDOW = new Window(PROJECT, NOON.minusSeconds(3600), NOON.plusSeconds(3600));
    private static final String CPU = MetricReads.CPU_USAGE;

    private final Storage storage;
    private TelemetryDatabase database;
    private Parts parts;

    EmbeddedMetricReadsTest(Storage storage) {
        this.storage = storage;
    }

    @BeforeEach
    void open(@TempDir Path directory) {
        database = new TelemetryDatabase(directory, storage);
        parts = database.parts;
        parts.get(MetricPointRepository.class).insert(List.of(point("a", 0, 10), point("a", 10, 30), point("b", 20, 50)));
    }

    @AfterEach
    void close() {
        database.close();
    }

    private static MetricPoint point(String server, int second, double value) {
        return new MetricPoint(PROJECT, CPU, value, Map.of("server_name", server), NOON.plusSeconds(second));
    }

    private Map<String, List<TimePoint>> query(String aggregation, List<String> groupBy) {
        return parts.get(MetricReads.class).query(new MetricReads.Query(WINDOW, CPU, 1, aggregation, Map.of(), groupBy, 0)).byKey();
    }

    private static Map<String, List<TimePoint>> all(double value) {
        return Map.of("__all__", List.of(new TimePoint(NOON, value)));
    }

    @Test
    void aggregates() {
        Map.of("avg", 30.0, "min", 10.0, "max", 50.0, "sum", 90.0, "count", 3.0, "last", 50.0)
                .forEach((aggregation, value) -> assertEquals(all(value), query(aggregation, List.of()), aggregation));
        assertEquals(Map.of("a", List.of(new TimePoint(NOON, 20)), "b", List.of(new TimePoint(NOON, 50))),
                query("avg", List.of("server_name")));
        assertEquals(20 / 60.0, query("rate", List.of()).get("__all__").getFirst().value(), 1e-9);
    }

    /** Points with gaps between them, on the edges of buckets and of the range. */
    @Test
    void aggregatesTheRowsOfEachBucket() {
        Random random = new Random(7);
        Instant from = NOON.plusSeconds(90);
        Window window = new Window(PROJECT, from, from.plusSeconds(1800));
        List<MetricPoint> points = new ArrayList<>();
        for (int minute = 0; minute < 40; minute += 1 + random.nextInt(4)) {
            for (int second : new int[] {0, 30, 59}) {
                points.add(new MetricPoint(PROJECT, "load", random.nextInt(100), Map.of("server_name", second == 30 ? "a" : "b"),
                        NOON.plusSeconds(60L * minute + second).plusNanos(second == 59 ? 999_999_999 : 0)));
            }
        }
        parts.get(MetricPointRepository.class).insert(points);
        Map<String, ToDoubleFunction<DoubleStream>> aggregations = Map.of("avg", values -> values.average().orElseThrow(),
                "min", values -> values.min().orElseThrow(), "max", values -> values.max().orElseThrow(), "sum", DoubleStream::sum,
                "count", DoubleStream::count);
        for (Map<String, String> filter : List.of(Map.<String, String>of(), Map.of("server_name", "a"))) {
            for (int minutes : new int[] {1, 7}) {
                Map<Instant, List<MetricPoint>> buckets = points.stream()
                        .filter(point -> !point.recordedAt().isBefore(window.from()) && !point.recordedAt().isAfter(window.to()))
                        .filter(point -> point.tags().entrySet().containsAll(filter.entrySet()))
                        .collect(Collectors.groupingBy(point -> Instant.ofEpochSecond(
                                point.recordedAt().getEpochSecond() / (60L * minutes) * (60L * minutes)), TreeMap::new, Collectors.toList()));
                aggregations.forEach((aggregation, of) -> assertEquals(
                        buckets.entrySet().stream().map(bucket -> new TimePoint(bucket.getKey(),
                                of.applyAsDouble(bucket.getValue().stream().mapToDouble(MetricPoint::value)))).toList(),
                        parts.get(MetricReads.class).query(new MetricReads.Query(window, "load", minutes, aggregation, filter, List.of(), 0))
                                .byKey().get("__all__"), aggregation + " of " + minutes + " minutes " + filter));
            }
        }
        assertEquals(Map.of(), parts.get(MetricReads.class)
                .query(new MetricReads.Query(window, "unknown", 1, "count", Map.of(), List.of(), 0)).byKey());
    }

    @Test
    void discovers() {
        MetricReads reads = parts.get(MetricReads.class);
        assertEquals(30, reads.average(WINDOW, CPU));
        assertEquals(0, reads.average(WINDOW, "unknown"));
        assertEquals(List.of("a", "b"), reads.servers(WINDOW));
        assertEquals(List.of("a", "b"), reads.tagValues(WINDOW, CPU, "server_name"));
        assertEquals(List.of(List.of("server_name")), reads.discover(WINDOW).stream().map(DiscoveredMetric::tagKeys).toList());
        assertEquals(List.of(new MetricReads.ServerSample("a", 30, NOON.plusSeconds(10), Map.of("server_name", "a")),
                new MetricReads.ServerSample("b", 50, NOON.plusSeconds(20), Map.of("server_name", "b"))),
                reads.latestPerServer(PROJECT, CPU, WINDOW.from()));
    }
}
