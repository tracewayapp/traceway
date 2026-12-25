package com.tracewayapp.traceway.repositories.telemetry.embedded;

import com.tracewayapp.traceway.app.Parts;
import com.tracewayapp.traceway.config.Storage;
import com.tracewayapp.traceway.controllers.OnEmbeddedStores;
import com.tracewayapp.traceway.controllers.TelemetryDatabase;
import com.tracewayapp.traceway.db.Db;
import com.tracewayapp.traceway.models.telemetry.HistogramCell;
import com.tracewayapp.traceway.models.telemetry.MetricPoint;
import com.tracewayapp.traceway.models.telemetry.histogram.Histogram;
import com.tracewayapp.traceway.query.promql.engine.Interruption;
import com.tracewayapp.traceway.query.promql.labels.Matcher;
import com.tracewayapp.traceway.query.promquery.HistogramGroups;
import com.tracewayapp.traceway.query.promquery.HistogramMetric;
import com.tracewayapp.traceway.query.promquery.HistogramRead;
import com.tracewayapp.traceway.query.promquery.PointRead;
import com.tracewayapp.traceway.query.promquery.PointSeries;
import com.tracewayapp.traceway.query.promquery.Resolution;
import com.tracewayapp.traceway.repositories.telemetry.MetricHistogramRepository;
import com.tracewayapp.traceway.repositories.telemetry.MetricPointRepository;
import com.tracewayapp.traceway.repositories.telemetry.MetricStore;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.Predicate;
import java.util.stream.Collectors;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The cases of Go's metric_series_repository_test.go. */
@OnEmbeddedStores
class EmbeddedMetricStoreTest {
    private static final Instant BASE = Instant.parse("2026-01-02T10:00:00Z");
    private static final Interruption NONE = Interruption.after(Duration.ofMinutes(1));
    private static final String SEPARATOR = "\u001f";

    @TempDir
    Path directory;
    private final Storage storage;
    private final UUID project = UUID.randomUUID();
    private TelemetryDatabase databases;
    private Parts parts;
    private Db db;
    private MetricStore store;

    EmbeddedMetricStoreTest(Storage storage) {
        this.storage = storage;
    }

    @BeforeEach
    void open() {
        databases = new TelemetryDatabase(directory, storage);
        parts = databases.parts;
        db = databases.db;
        store = parts.get(MetricStore.class);
    }

    @AfterEach
    void close() {
        databases.close();
    }

    private MetricPoint point(String name, double value, Map<String, String> tags, Instant at) {
        return new MetricPoint(project, name, value, tags, at);
    }

    private void insert(List<MetricPoint> points) {
        parts.get(MetricPointRepository.class).insert(points);
    }

    private void insertRequests() {
        List<MetricPoint> points = new ArrayList<>();
        for (int i = 0; i < 12; i++) {
            Instant at = BASE.plusSeconds(10L * i);
            points.add(point("http.requests", i, Map.of("host.name", "a", "region", "eu"), at));
            points.add(point("http.requests", 100 + i, Map.of("host.name", "b", "region", "us"), at));
            points.add(point("queue.depth", 5, Map.of("host.name", "a"), at));
        }
        points.add(new MetricPoint(UUID.randomUUID(), "http.requests", 1, Map.of("host.name", "a"), BASE));
        insert(points);
    }

    /** A read of the metrics around {@link #BASE}, changed where a test needs it. */
    private static final class Read {
        private final List<String> names;
        private Instant from = BASE.minusSeconds(60);
        private Instant to = BASE.plusSeconds(3600);
        private Resolution resolution = Resolution.RAW;
        private List<PointRead.TagFilter> filters = List.of();
        private Set<String> counters = Set.of();
        private PointRead.Pick pick = PointRead.Pick.AVERAGE;
        private int maxSamples;
        private boolean seriesOnly;

        Read(String... names) {
            this.names = List.of(names);
        }

        Read between(Instant from, Instant to) {
            this.from = from;
            this.to = to;
            return this;
        }

        Read by(Resolution resolution) {
            this.resolution = resolution;
            return this;
        }

        Read where(String key, String value) {
            filters = new ArrayList<>(filters);
            filters.add(new PointRead.TagFilter(key, value));
            return this;
        }

        Read picking(PointRead.Pick pick, String... counters) {
            this.pick = pick;
            this.counters = Set.of(counters);
            return this;
        }

        Read atMost(int samples) {
            maxSamples = samples;
            return this;
        }

        Read seriesOnly() {
            seriesOnly = true;
            return this;
        }

        PointRead done() {
            return new PointRead(names, from, to, resolution, filters, counters, pick, maxSamples, seriesOnly);
        }
    }

    private List<PointSeries> points(Read read) {
        return store.points(project, read.done(), NONE);
    }

    @Test
    void namesTheMetricsOfTheRange() {
        insertRequests();
        assertEquals(List.of("http.requests", "queue.depth"), store.pointMetrics(project, BASE, BASE.plusSeconds(60), NONE));
        assertEquals(List.of(), store.pointMetrics(project, BASE.minusSeconds(60), BASE.minusSeconds(1), NONE));
    }

    @Test
    void readsPointsAsStored() {
        insertRequests();
        List<PointSeries> series = points(new Read("http.requests", "queue.depth"));
        assertEquals(3, series.size());
        PointSeries first = series.stream().filter(s -> s.name().equals("http.requests") && s.tags().get("region").equals("eu")).findFirst()
            .orElseThrow();
        assertEquals(BASE.toEpochMilli(), first.times()[0]);
        assertArrayEquals(new double[] {0, 1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11}, first.values());
    }

    /** An escaped label finds the dotted tag; a plain one only itself. */
    @Test
    void filtersByTags() {
        insertRequests();
        List<PointSeries> series = points(new Read("http.requests").where("host_name", "b").where("region", "us"));
        assertEquals(List.of(Map.of("host.name", "b", "region", "us")), series.stream().map(PointSeries::tags).toList());
    }

    @Test
    void computesCoarserSteps() {
        insertRequests();
        assertFirstMinute(2.5, PointRead.Pick.AVERAGE);
        assertFirstMinute(5, PointRead.Pick.AVERAGE, "http.requests");
        assertFirstMinute(0, PointRead.Pick.MIN);
        assertFirstMinute(5, PointRead.Pick.MAX);
        List<PointSeries> days = points(new Read("http.requests").by(Resolution.DAY));
        assertEquals(2, days.size());
        assertArrayEquals(new long[] {Instant.parse("2026-01-02T00:00:00Z").toEpochMilli()}, days.getFirst().times());
    }

    private void assertFirstMinute(double value, PointRead.Pick pick, String... counters) {
        PointSeries series = points(new Read("http.requests").where("host_name", "a").by(Resolution.MINUTE).picking(pick, counters)).getFirst();
        assertArrayEquals(new long[] {BASE.toEpochMilli(), BASE.plusSeconds(60).toEpochMilli()}, series.times());
        assertEquals(value, series.values()[0]);
    }

    @Test
    void refusesTooManySamplesButCutsALookupShort() {
        insertRequests();
        assertThrows(PointRead.TooManySamples.class, () -> points(new Read("http.requests").atMost(10)));
        assertEquals(3, points(new Read("http.requests", "queue.depth").by(Resolution.DAY).seriesOnly().atMost(10)).size());
        assertEquals(2, points(new Read("http.requests", "queue.depth").by(Resolution.DAY).seriesOnly().atMost(1)).size());
    }

    /** Tag keys are matched as stored, case and punctuation included. */
    @Test
    void matchesOddTagKeys() {
        List<String> keys = List.of("q\"k", "a\\b", "a\\_b", "p%q", "host.name", "HOST.NAME", "x[0]");
        insert(keys.stream().map(key -> point("odd", 1, Map.of(key, "v"), BASE)).toList());
        for (String key : List.of("q\"k", "a\\b", "a\\_b", "p%q", "x[0]")) {
            assertEquals(List.of(Map.of(key, "v")), points(new Read("odd").where(key, "v")).stream().map(PointSeries::tags).toList());
        }
        assertEquals(List.of(Map.of("host.name", "v")), points(new Read("odd").where("host_name", "v")).stream().map(PointSeries::tags).toList());
    }

    /** A bucket holds the points up to its end, however close to it they are. */
    @Test
    void bucketsAtTheMinuteBoundary() {
        Instant next = BASE.plusSeconds(60);
        insert(List.of(point("edge", 1, Map.of(), next.minusNanos(100_000)), point("edge", 5, Map.of(), next.plusNanos(100_000))));
        PointSeries series = points(new Read("edge").by(Resolution.MINUTE)).getFirst();
        assertArrayEquals(new long[] {BASE.toEpochMilli(), next.toEpochMilli()}, series.times());
        assertArrayEquals(new double[] {1, 5}, series.values());
    }

    @Test
    void aLookupKeepsToTheRange() {
        insert(List.of(point("cpu", 1, Map.of("host.name", "old"), BASE.minusSeconds(3 * 3600)),
            point("cpu", 1, Map.of("host.name", "new"), BASE.minusSeconds(600))));
        List<PointSeries> series = points(new Read("cpu").between(BASE.minusSeconds(3600), BASE).by(Resolution.DAY).seriesOnly().atMost(10));
        assertEquals(List.of(Map.of("host.name", "new")), series.stream().map(PointSeries::tags).toList());
    }

    private void insertCell(Map<String, String> dims, int observations) {
        Histogram histogram = new Histogram();
        for (int i = 0; i < observations; i++) {
            histogram.observe(10, 1);
        }
        parts.get(MetricHistogramRepository.class).insertCells(List.of(new HistogramCell(project, "lat", BASE, dims, histogram)));
    }

    private HistogramGroups histograms(int maxGroups, List<String> groupBy, Predicate<Map<String, String>> keep, Matcher... matchers) {
        return store.histograms(project, new HistogramRead("lat", BASE.minusSeconds(3600), BASE.plusSeconds(3600), 1, groupBy,
            List.of(matchers), keep, maxGroups), NONE);
    }

    /** Also a value that reads like the placeholder of an empty group, or holds the separator of the names shown. */
    @Test
    void tellsGroupsApartByTheirExactValues() {
        insertCell(Map.of("a", "(empty)"), 1);
        insertCell(Map.of(), 1);
        insertCell(Map.of("a", "x" + SEPARATOR, "b", "y"), 1);
        insertCell(Map.of("a", "x", "b", SEPARATOR + "y"), 1);
        HistogramGroups groups = histograms(100, List.of("a", "b"), _ -> true);
        assertFalse(groups.truncated());
        assertEquals(Set.of(Map.of("a", "(empty)", "b", ""), Map.of("a", "", "b", ""), Map.of("a", "x" + SEPARATOR, "b", "y"),
            Map.of("a", "x", "b", SEPARATOR + "y")), groups.groups().stream().map(HistogramGroups.Group::tags).collect(Collectors.toSet()));
        assertTrue(groups.groups().stream().allMatch(g -> g.points().size() == 1 && g.points().getFirst().histogram().count() == 1));
        assertEquals(List.of(new HistogramMetric("lat", List.of("a", "b"))), store.histogramMetrics(project, BASE, BASE.plusSeconds(1), NONE));
    }

    /** A quiet group that is the only match is read however many busier ones there are. */
    @Test
    void matchesBeforeItChoosesTheBusiestGroups() {
        List<String> hosts = List.of("busy-1", "busy-2", "busy-3", "target");
        hosts.forEach(host -> insertCell(Map.of("a", host), 10 * (4 - hosts.indexOf(host))));
        List<String> byHost = List.of("a");
        assertTarget("target", histograms(1, byHost, _ -> true, new Matcher(Matcher.Type.REGEXP, "a", "tar.*")));
        assertTarget("target", histograms(1, byHost, _ -> true, new Matcher(Matcher.Type.NOT_REGEXP, "a", "busy-.*")));
        assertTarget("target", histograms(1, byHost, _ -> true, new Matcher(Matcher.Type.NOT_EQUAL, "a", "busy-1"),
            new Matcher(Matcher.Type.NOT_EQUAL, "a", "busy-2"), new Matcher(Matcher.Type.NOT_EQUAL, "a", "busy-3")));
        assertTarget("target", histograms(1, byHost, _ -> true, new Matcher(Matcher.Type.EQUAL, "a", "target")));
        assertTarget("busy-2", histograms(10, byHost, tags -> tags.get("a").equals("busy-2")));
        assertEquals(List.of(), histograms(10, byHost, _ -> true, new Matcher(Matcher.Type.REGEXP, "a", "busy")).groups());
        HistogramGroups busiest = histograms(1, byHost, _ -> true);
        assertTrue(busiest.truncated());
        assertEquals("busy-1", busiest.groups().getFirst().tags().get("a"));
    }

    private static void assertTarget(String host, HistogramGroups groups) {
        assertEquals(List.of(Map.of("a", host)), groups.groups().stream().map(HistogramGroups.Group::tags).toList());
    }
}
