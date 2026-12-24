package com.tracewayapp.traceway.slo;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.tracewayapp.traceway.alerting.ClosesDatabases;
import com.tracewayapp.traceway.alerting.TestServer;
import com.tracewayapp.traceway.config.Config;
import com.tracewayapp.traceway.config.Storage;
import com.tracewayapp.traceway.db.Db;
import com.tracewayapp.traceway.db.Repositories;
import com.tracewayapp.traceway.ingest.registry.MetricRegistryRepository;
import com.tracewayapp.traceway.ingest.registry.SqlMetricRegistryRepository;
import com.tracewayapp.traceway.json.RawJson;
import com.tracewayapp.traceway.monitors.model.CheckResult;
import com.tracewayapp.traceway.monitors.store.CheckResultRepository;
import com.tracewayapp.traceway.monitors.store.EmbeddedCheckResultRepository;
import com.tracewayapp.traceway.queries.logquery.LogStore;
import com.tracewayapp.traceway.queries.logquery.EmbeddedLogStore;
import com.tracewayapp.traceway.queries.promquery.EmbeddedMetricStore;
import com.tracewayapp.traceway.queries.promquery.MetricStore;
import com.tracewayapp.traceway.telemetry.OnEmbeddedStores;
import com.tracewayapp.traceway.telemetry.histogram.Histogram;
import com.tracewayapp.traceway.telemetry.histogram.HistogramPoint;
import com.tracewayapp.traceway.telemetry.model.Endpoint;
import com.tracewayapp.traceway.telemetry.model.ExceptionStackTrace;
import com.tracewayapp.traceway.telemetry.model.HistogramCell;
import com.tracewayapp.traceway.telemetry.model.LogRecord;
import com.tracewayapp.traceway.telemetry.model.MetricPoint;
import com.tracewayapp.traceway.telemetry.model.SessionUpsert;
import com.tracewayapp.traceway.telemetry.read.EmbeddedDialect;
import com.tracewayapp.traceway.telemetry.read.EmbeddedHistogramReads;
import com.tracewayapp.traceway.telemetry.read.EmbeddedMetricReads;
import com.tracewayapp.traceway.telemetry.read.HistogramReads;
import com.tracewayapp.traceway.telemetry.read.MetricReads;
import com.tracewayapp.traceway.telemetry.read.SliBucket;
import com.tracewayapp.traceway.telemetry.read.Window;
import com.tracewayapp.traceway.telemetry.store.EndpointRepository;
import com.tracewayapp.traceway.telemetry.store.ExceptionRepository;
import com.tracewayapp.traceway.telemetry.store.LogRecordRepository;
import com.tracewayapp.traceway.telemetry.store.MetricHistogramRepository;
import com.tracewayapp.traceway.telemetry.store.MetricPointRepository;
import com.tracewayapp.traceway.telemetry.store.SessionRepository;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.IntStream;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;

@OnEmbeddedStores
@ExtendWith(ClosesDatabases.class)
class SloWorkerTest {
    private static final Duration WEEK = Duration.ofDays(7);
    private static final String AVAILABILITY = "{\"endpoint\":\"\",\"good\":\"availability\"}";

    private UUID project;
    private SloWorker worker;
    private final Instant minute = Instant.now().truncatedTo(ChronoUnit.MINUTES);
    private final Storage storage;
    private final Instant now = minute.plusSeconds(30);

    SloWorkerTest(Storage storage) {
        this.storage = storage;
    }

    @BeforeEach
    void start(@TempDir Path directory) throws Exception {
        project = new TestServer(storage, directory, Map.of()).project;
        Config config = new Config(storage, name -> "");
        Slos.init(config);
        EmbeddedDialect dialect = EmbeddedDialect.of(storage);
        Repositories.register(MetricReads.class, new EmbeddedMetricReads(dialect));
        Repositories.register(HistogramReads.class, new EmbeddedHistogramReads(dialect));
        Repositories.register(CheckResultRepository.class, new EmbeddedCheckResultRepository(dialect));
        Repositories.register(MetricRegistryRepository.class, new SqlMetricRegistryRepository());
        Repositories.register(MetricStore.class, EmbeddedMetricStore.of(Db.telemetry()));
        Repositories.register(LogStore.class, EmbeddedLogStore.of(Db.telemetry()));
        worker = new SloWorker(config);
    }

    private Slo create(String kind, String config, double target, int sliceMinutes) {
        SliDefinition sli = new SliDefinition(kind, new RawJson(config), sliceMinutes);
        Slo slo = Slo.created(project, "test", "", sli, target, 7, true, null);
        return load(Db.transaction(tx -> SloRepository.get().create(tx, slo)));
    }

    private static Slo load(int id) {
        return Db.transaction(tx -> SloRepository.get().findById(tx, id)).orElseThrow();
    }

    private static void change(String sql, Object... values) {
        Db.transaction(tx -> tx.execute(sql, values));
    }

    private Endpoint request(String endpoint, int status, Instant at) {
        return new Endpoint(UUID.randomUUID(), project, endpoint, 50_000_000, at, status, 0, "127.0.0.1", Map.of(), "", "",
                "", "", "", false, true);
    }

    private Endpoint request(int status, Instant at) {
        return request("GET /users", status, at);
    }

    private static void store(List<Endpoint> requests) {
        EndpointRepository.get().insert(requests);
    }

    private Events sum(Slo slo, Instant from, Instant to) {
        return SloBucketRepository.get().sum(project, slo.id(), from, to);
    }

    @Test
    void computesEndpointAvailabilityAndLateData() {
        List<Endpoint> requests = new ArrayList<>();
        for (int ago = 1; ago <= 20; ago++) {
            for (int i = 0; i < 10; i++) {
                requests.add(request(i < 9 ? 200 : 500, now.minus(Duration.ofMinutes(ago)).plusSeconds(i)));
            }
        }
        store(requests);
        Slo slo = create("endpoint", AVAILABILITY, 99, 1);

        worker.run(now);

        Slo computed = load(slo.id());
        assertEquals("breached", computed.status());
        assertEquals(90, computed.currentSli(), 0.1);
        assertTrue(computed.budgetRemaining() <= -800);
        assertEquals(minute, computed.lastBucketAt());
        assertFalse(computed.historyFrom().isAfter(minute.minus(WEEK)));
        assertEquals(new Events(180, 200), sum(slo, minute.minus(WEEK), minute));

        store(List.of(request(200, now.minus(Duration.ofMinutes(3)).plusSeconds(20))));
        worker.run(now.plusSeconds(60));
        worker.run(now.plusSeconds(120));
        assertEquals(new Events(181, 201), sum(slo, minute.minus(WEEK), minute.plusSeconds(120)));
    }

    @Test
    void metricSlicesWithoutAValueCountOnlySinceTheDefinition() {
        Instant closed = Computation.floor(now, Duration.ofMinutes(5));
        MetricPointRepository.get().insert(List.of(point("cpu.used_pcnt", 40, closed.minusSeconds(290)),
                point("cpu.used_pcnt", 95, closed.minusSeconds(590)), point("cpu.used_pcnt", 10, closed.minusSeconds(890))));
        String config = "{\"metricName\":\"cpu.used_pcnt\",\"tags\":{},\"aggregation\":\"avg\",\"operator\":\"lt\","
                + "\"threshold\":90,\"missingIsBad\":%s}";
        Slo strict = create("metric", config.formatted(true), 99, 5);
        Slo lenient = create("metric", config.formatted(false), 50, 5);
        Db.transaction(tx -> tx.createUpdate("UPDATE slos SET sli_since = :since WHERE id = :id")
                .bind("since", closed.minus(Duration.ofMinutes(30))).bind("id", strict.id()).execute());

        worker.run(now);

        assertEquals(new Events(2, 6), sum(strict, closed.minus(WEEK), closed));
        assertEquals(new Events(2, 3), sum(lenient, closed.minus(WEEK), closed));
        assertEquals("ok", load(lenient.id()).status());
    }

    private MetricPoint point(String name, double value, Instant at) {
        return new MetricPoint(project, name, value, Map.of(), at);
    }

    private HistogramCell cell(Instant at, double value, int count) {
        Histogram histogram = new Histogram();
        IntStream.range(0, count).forEach(i -> histogram.observe(value, 1));
        return new HistogramCell(project, "browser.web_vital.lcp", at, Map.of("service.version", "4.2"), histogram);
    }

    @Test
    void countsEveryObservationOfADistribution() throws Exception {
        Instant closed = Computation.floor(now, Duration.ofMinutes(5));
        MetricHistogramRepository.get().insertCells(List.of(cell(closed.minusSeconds(240), 1200, 60),
                cell(closed.minusSeconds(180), 5000, 20), cell(closed.minusSeconds(720), 1900, 15),
                cell(closed.minusSeconds(780), 8000, 5)));
        Slo slo = create("metric", distribution("lte"), 75, 5);

        worker.run(now);

        assertEquals(new Events(75, 100), sum(slo, closed.minus(WEEK), closed));
        assertEquals("ok", load(slo.id()).status());
    }

    @Test
    void anHourlyRowIsSpreadOverAChartOnly() {
        Instant hour = now.truncatedTo(ChronoUnit.HOURS).minus(Duration.ofHours(48));
        MetricHistogramRepository repository = MetricHistogramRepository.get();
        repository.insertCells(List.of(cell(hour.plusSeconds(600), 8, 60)));
        assertEquals(1, repository.compact(now.minus(Duration.ofHours(24))));
        Instant end = hour.plusSeconds(3599);
        List<HistogramPoint> points = new EmbeddedHistogramReads(EmbeddedDialect.of(storage)).query(new Window(project, hour, end), "browser.web_vital.lcp", 30,
                Map.of(), List.of(), 1).groups().values().iterator().next();
        assertEquals(List.of(60.0), points.stream().map(p -> p.histogram().count()).toList());
        assertEquals(List.of(30.0, 30.0), HistogramPoint.spread(points, 30, hour, end).stream()
                .map(p -> p.histogram().count()).toList());
    }

    private static String distribution(String operator) {
        return "{\"metricName\":\"browser.web_vital.lcp\",\"tags\":{},\"aggregation\":\"distribution\",\"operator\":\""
                + operator + "\",\"threshold\":2500}";
    }

    @Test
    void anObservationOnTheThresholdFollowsTheOperator() throws Exception {
        Instant at = minute.minusSeconds(60);
        MetricHistogramRepository.get().insertCells(List.of(cell(at, 2500, 10)));
        for (var expected : Map.of("lt", 0L, "lte", 10L, "gt", 0L, "gte", 10L).entrySet()) {
            Slo slo = create("metric", distribution(expected.getKey()), 75, 1);
            assertEquals(List.of(new SliBucket(at, expected.getValue(), 10)), SliceReader.read(slo, at, minute), expected.getKey());
        }
    }

    @Test
    void missedProbesDoNotCount() {
        Instant at = now.minus(Duration.ofMinutes(5));
        List<String> outcomes = List.of("up", "up", "down", "missed", "up");
        for (int i = 0; i < outcomes.size(); i++) {
            probe(3, i + 1, outcomes.get(i), at.plusSeconds(10L * i));
        }
        probe(4, 9, "down", at);
        Slo slo = create("monitor", "{\"checkIds\":[3]}", 90, 1);

        worker.run(now);

        assertEquals(75, load(slo.id()).currentSli());
        assertEquals("breached", load(slo.id()).status());
    }

    private void probe(int check, int run, String status, Instant at) {
        CheckResultRepository.get().insert(new CheckResult(project, check, run, "http", at, at, status, 12, 0, "", "", "", "",
                -1), Duration.ofSeconds(5));
    }

    @Test
    void aTickThatStartedBeforeAnEditDoesNotWriteItsSnapshot() {
        List<Endpoint> requests = new ArrayList<>();
        for (int ago = 1; ago <= 120; ago++) {
            requests.add(request("GET /old", 500, now.minus(Duration.ofMinutes(ago))));
            requests.add(request("GET /new", 200, now.minus(Duration.ofMinutes(ago))));
        }
        store(requests);
        Slo old = create("endpoint", "{\"endpoint\":\"GET /old\",\"good\":\"availability\"}", 99, 1);
        SliDefinition replacement = new SliDefinition("endpoint",
                new RawJson("{\"endpoint\":\"GET /new\",\"good\":\"availability\"}"), 1);
        Db.transaction(tx -> {
            SloRepository.get().update(tx, old.edited("test", "", replacement, 99, 7, true));
            SloRepository.get().resetHistory(tx, old.id(), now);
            return null;
        });

        worker.compute(List.of(old), now, System.nanoTime());
        assertNull(load(old.id()).lastBucketAt());

        worker.run(now.plusSeconds(60));
        assertEquals(100, load(old.id()).currentSli());
    }

    @Test
    void slicesStayWhenOnlyTheTargetChanged() {
        store(List.of(request(200, now.minusSeconds(120))));
        Slo slo = create("endpoint", AVAILABILITY, 99, 1);
        Db.transaction(tx -> {
            SloRepository.get().update(tx, slo.edited("test", "", new SliDefinition("endpoint", slo.sliConfig(), 1), 95, 7, true));
            return null;
        });

        worker.compute(List.of(slo), now, System.nanoTime());

        assertEquals(1, sum(slo, now.minus(Duration.ofHours(1)), now).total());
    }

    @Test
    void slicesOfADeletedObjectiveGo() {
        store(List.of(request(200, now.minusSeconds(120))));
        Slo slo = create("endpoint", AVAILABILITY, 99, 1);
        change("DELETE FROM slos WHERE id = ?", slo.id());

        worker.compute(List.of(slo), now, System.nanoTime());

        assertEquals(new Events(0, 0), sum(slo, now.minus(WEEK), now));
    }

    @Test
    void fillsTheGapOfAnOutage() {
        store(IntStream.rangeClosed(1, 96).mapToObj(hour -> request(500, now.minus(Duration.ofHours(hour)))).toList());
        Slo slo = create("endpoint", AVAILABILITY, 99, 1);
        worker.compute(List.of(slo), now.minus(Duration.ofHours(72)), System.nanoTime());

        worker.run(now);

        assertNull(load(slo.id()).gapFrom());
        assertNull(load(slo.id()).gapTo());
        assertEquals(96, sum(slo, minute.minus(WEEK), minute).total());
    }

    private List<UUID> sessions(Instant start) {
        List<UUID> ids = IntStream.range(0, 10).mapToObj(i -> UUID.randomUUID()).toList();
        SessionRepository.get().upsert(IntStream.range(0, 10).mapToObj(i -> new SessionUpsert(ids.get(i), project,
                start.plusSeconds(i), null, 0, "", Map.of(), "", "", "")).toList());
        return ids;
    }

    private void crash(UUID session, Instant at) {
        ExceptionRepository.get().insert(List.of(new ExceptionStackTrace(UUID.randomUUID(), project, "", "", "", "crash",
                "SIGSEGV", at, Map.of(), "", "", false, session)));
    }

    @Test
    void aCrashLateInASessionCounts() {
        List<UUID> sessions = sessions(now.minusSeconds(120));
        Slo slo = create("session", "{}", 99, 1);
        for (int i = 0; i < 30; i++) {
            worker.run(now.plusSeconds(60L * i));
        }
        crash(sessions.getFirst(), now.plus(Duration.ofMinutes(30)));
        for (int i = 30; i < 45; i++) {
            worker.run(now.plusSeconds(60L * i));
        }
        assertEquals(90, load(slo.id()).currentSli());
    }

    @Test
    void aCrashUploadedTheNextDayCounts() {
        Instant then = now.minus(Duration.ofHours(48));
        List<UUID> sessions = sessions(then.minusSeconds(120));
        Slo slo = create("session", "{}", 99, 1);
        worker.run(then);
        worker.run(then.plus(Duration.ofHours(1)));
        crash(sessions.getFirst(), then.minusSeconds(80));
        worker.run(then.plus(Duration.ofHours(25)));
        assertEquals(90, load(slo.id()).currentSli());
    }

    @Test
    void theKeptSumsMatchAFullRead() {
        Instant start = now.truncatedTo(ChronoUnit.HOURS).minus(Duration.ofHours(6)).plusSeconds(30);
        List<Endpoint> seed = new ArrayList<>();
        for (int i = -90; i < 180; i++) {
            Instant at = start.minus(WEEK).plus(Duration.ofMinutes(i));
            seed.add(request(200, at));
            seed.add(request(500, at));
        }
        for (int i = 1; i < 600; i += 7) {
            seed.add(request(200, start.minus(Duration.ofMinutes(i))));
        }
        store(seed);
        Slo slo = create("endpoint", AVAILABILITY, 99, 1);
        int incremental = 0;
        for (int i = 0; i < 180; i++) {
            Instant at = start.plus(Duration.ofMinutes(i));
            if (i % 5 == 0) {
                store(List.of(request(500, at.minusSeconds(180))));
            }
            if (i == 90) {
                store(List.of(request(500, at.minus(Duration.ofHours(20)))));
            }
            if (i == 91) {
                Instant resume = at.minus(Duration.ofHours(21)).truncatedTo(ChronoUnit.MINUTES);
                Db.transaction(tx -> tx.createUpdate("UPDATE slos SET last_bucket_at = :at WHERE id = :id").bind("at", resume)
                        .bind("id", slo.id()).execute());
            }
            worker.run(at);
            incremental += worker.health().lastTick().fullSnapshots() == 0 ? 1 : 0;
            Instant closed = at.truncatedTo(ChronoUnit.MINUTES);
            assertEquals(sum(slo, closed.minus(WEEK), closed).sli() * 100, load(slo.id()).currentSli(), "minute " + i);
        }
        assertTrue(incremental >= 150, "only " + incremental + " of 180 ticks used the kept sums");
    }

    @Test
    void reportsTimeoutsAndTheSlowest() {
        Slo first = create("endpoint", AVAILABILITY, 99, 1);
        Slo second = create("task", "{}", 99, 1);
        worker = new SloWorker(new Config(storage, name -> ""), Duration.ZERO);
        SloHealth.Tick tick = worker.compute(List.of(first, second), now, System.nanoTime());
        assertEquals(2, tick.timeouts());
        assertEquals(2, tick.errors());
        assertEquals(2, worker.health().timeoutsTotal());
        assertNotNull(tick.slowest());
        assertNull(load(first.id()).computedAt());
    }

    @Test
    void freshnessShowsWhatIsStaleOrUnfinished() {
        Slo fresh = create("endpoint", AVAILABILITY, 99, 1);
        Slo stale = create("endpoint", AVAILABILITY, 99, 1);
        create("endpoint", AVAILABILITY, 99, 1);
        worker.run(now);
        Db.transaction(tx -> tx.createUpdate("UPDATE slos SET computed_at = :at WHERE id = :id")
                .bind("at", now.minus(Duration.ofMinutes(10))).bind("id", stale.id()).execute());
        change("UPDATE slos SET computed_at = NULL, history_from = NULL WHERE id NOT IN (?, ?)", fresh.id(), stale.id());

        SloHealth.Freshness freshness = SloHealth.Freshness.read(now);
        assertEquals(3, freshness.enabled());
        assertEquals(2, freshness.stale());
        assertEquals(1, freshness.backfillPending());
        assertTrue(freshness.maxStalenessSec() >= 600);
    }

    private static String promql(String query, double threshold) {
        return "{\"type\":\"promql\",\"query\":\"" + query + "\",\"operator\":\"lt\",\"threshold\":" + threshold
                + ",\"missingIsBad\":true}";
    }

    @Test
    void aQueryGivesOneNumberPerSlice() throws Exception {
        Instant end = Computation.floor(now, Duration.ofMinutes(5));
        Instant start = end.minus(Duration.ofMinutes(15));
        MetricPointRepository.get().insert(IntStream.of(1, 5, 12)
                .mapToObj(m -> point("queue.depth", 1, start.plus(Duration.ofMinutes(m)))).toList());
        Slo slo = create("metric", promql("sum(sum_over_time(queue_depth[$__range]))", 2), 99, 5);
        Db.transaction(tx -> tx.createUpdate("UPDATE slos SET sli_since = :at WHERE id = :id").bind("at", start)
                .bind("id", slo.id()).execute());

        assertEquals(List.of(new SliBucket(start, 0, 1), new SliBucket(start.plusSeconds(300), 0, 1),
                new SliBucket(start.plusSeconds(600), 1, 1)), SliceReader.read(load(slo.id()), start, end));
        worker.run(end.plusSeconds(1));
        assertEquals(100 / 3.0, load(slo.id()).currentSli(), 1e-9);
        assertEquals("breached", load(slo.id()).status());
    }

    @Test
    void aLogQueryGivesOneNumberPerSlice() throws Exception {
        Instant end = Computation.floor(now, Duration.ofMinutes(5));
        Instant start = end.minus(Duration.ofMinutes(15));
        for (int m : new int[] {1, 5, 12}) {
            log(project, start.plus(Duration.ofMinutes(m)));
        }
        log(UUID.randomUUID(), end);
        Slo slo = create("metric", """
                {"type":"logql","query":"sum(count_over_time({service_name=\\"api\\"} |= \\"failed\\" [$__auto]))",\
                "operator":"lt","threshold":2,"missingIsBad":true}""", 99, 5);
        change("UPDATE slos SET sli_since = ? WHERE id = ?", start, slo.id());

        assertEquals(List.of(new SliBucket(start, 0, 1), new SliBucket(start.plusSeconds(300), 0, 1),
                new SliBucket(start.plusSeconds(600), 1, 1)), SliceReader.read(load(slo.id()), start, end));
    }

    @Test
    void aCounterReadsTheSameWhereverTheReadStarts() throws Exception {
        change("INSERT INTO metric_registry (project_id, name, metric_type, unit, description, created_at)"
                + " VALUES (?, 'requests', 'counter', '', '', ?)", project, now);
        SqliteMetricPointRepository points = new SqliteMetricPointRepository();
        points.insert(List.of(point("requests", 100, minute.minusSeconds(40 * 60)), point("requests", 150, minute.minusSeconds(30 * 60)),
                point("requests", 10, minute.minusSeconds(20 * 60)), point("requests", 30, minute.minusSeconds(60))));
        Slo slo = create("metric", promql("requests", 100), 99, 1);
        List<Duration> windows = List.of(Duration.ofHours(1), Duration.ofMinutes(1));
        for (Duration window : windows) {
            assertEquals(1, SliceReader.read(slo, minute.minus(window), minute).getLast().good(), window::toString);
        }

        // PromQL drops empty labels, which would merge these two counters into a total that depends on where the read starts.
        points.insert(List.of(new MetricPoint(project, "requests", 30, Map.of("node", ""), minute.minusSeconds(60))));
        for (Duration window : windows) {
            assertThrows(SliQuery.ProblemException.class, () -> SliceReader.read(slo, minute.minus(window), minute), window::toString);
        }
    }

    private static void log(UUID project, Instant at) {
        LogRecordRepository.get().insert(List.of(new LogRecord(UUID.randomUUID(), project, at, "", "", 0, "", 0, "api", "failed",
                "", Map.of(), "", "", "", Map.of(), Map.of())));
    }

    @Test
    void aQueryWithSeveralValuesIsRefused() {
        Slo slo = create("metric",
                promql("vector(1) or label_replace(vector(2), \\\"job\\\", \\\"b\\\", \\\"job\\\", \\\".*\\\")", 0), 99, 1);
        assertThrows(SliQuery.ProblemException.class, () -> SliceReader.read(slo, minute.minusSeconds(60), minute));
    }

    @Test
    void aQueryIsStoredUnderAKindOldWorkersRefuse() {
        Slo slo = create("metric", promql("vector(1)", 0), 99, 5);
        assertEquals("metric_query", storedKind(slo));
        assertEquals("metric", load(slo.id()).sliKind());
        assertThrows(java.io.IOException.class, () -> SliConfig.parse("metric_query", slo.sliConfig()));
        SliDefinition named = new SliDefinition("metric",
                new RawJson("{\"metricName\":\"queue\",\"aggregation\":\"avg\",\"operator\":\"gt\",\"threshold\":0}"), 5);
        Db.transaction(tx -> {
            SloRepository.get().update(tx, slo.edited("test", "", named, 99, 7, true));
            return null;
        });
        assertEquals("metric", storedKind(slo));
        assertEquals(1, load(slo.id()).revision());
    }

    private static String storedKind(Slo slo) {
        return Db.transaction(tx -> tx.createQuery("SELECT sli_kind FROM slos WHERE id = :id").bind("id", slo.id())
                .mapTo(String.class).one());
    }
}
