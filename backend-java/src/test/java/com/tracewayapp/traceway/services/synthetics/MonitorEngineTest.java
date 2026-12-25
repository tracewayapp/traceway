package com.tracewayapp.traceway.services.synthetics;

import com.sun.net.httpserver.HttpServer;
import com.tracewayapp.traceway.app.Parts;
import com.tracewayapp.traceway.app.bindings.MonitorDatabase;
import com.tracewayapp.traceway.config.SyntheticsSettings.BrowserMode;
import com.tracewayapp.traceway.models.synthetics.CheckRun;
import com.tracewayapp.traceway.models.synthetics.SyntheticCheck;
import com.tracewayapp.traceway.repositories.telemetry.CheckResultRepository;
import com.tracewayapp.traceway.repositories.transactional.CheckIncidentRepository;
import com.tracewayapp.traceway.repositories.transactional.CheckRunRepository;
import com.tracewayapp.traceway.repositories.transactional.IncidentUpdateRepository;
import com.tracewayapp.traceway.repositories.transactional.SyntheticCheckRepository;
import com.tracewayapp.traceway.storage.ObjectStore;
import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.sql.Connection;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

@Timeout(30)
class MonitorEngineTest {
    private static final Set<String> HTTP = Set.of("http");
    private static final String NOWHERE = "http://example.invalid";
    private static final Duration LONG = Duration.ofSeconds(5);

    private final Instant now = Instant.now();
    private final Artifacts artifacts = new Artifacts();
    private RunFinisher quiet;
    private Scheduler scheduler;
    private MonitorDatabase db;
    private Parts parts;
    private HttpServer server;

    @BeforeEach
    void open(@TempDir Path dir) throws IOException {
        db = new MonitorDatabase(dir);
        parts = db.parts;
        parts.with(ObjectStore.class, artifacts);
        quiet = finisher(transition -> null);
        scheduler = scheduler(BrowserMode.OFF);
        server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.setExecutor(task -> Thread.ofVirtual().start(task));
        server.start();
    }

    @AfterEach
    void close() {
        server.stop(0);
        db.close();
    }

    // ---- scheduling ------------------------------------------------------------------------------------------

    @Test
    void queuesADueCheckOnce() {
        SyntheticCheck check = http(NOWHERE, 60, now.minusSeconds(60));
        scheduler.tick(now);
        scheduler.tick(now);
        CheckRun run = onlyRun();
        assertEquals("queued", run.status());
        assertEquals(now.plusSeconds(60), run.expiresAt());
        assertEquals(now.plusSeconds(60), db.reload(check).nextRunAt());
    }

    @Test
    void neverQueuesPausedChecks() {
        SyntheticCheck check = http(NOWHERE, 60, now.minusSeconds(60));
        db.db.transaction(() -> db.db.main().jdbc().sql("UPDATE synthetic_checks SET enabled = 0 WHERE id = ?").params(check.id()).update());
        scheduler.tick(now);
        assertEquals(List.of(), db.runs());
    }

    @Test
    void movesBrowserChecksOnWhileNobodyExecutesThem() {
        SyntheticCheck check = db.check("browser", "{\"script\":\"x\"}", 60, 1, now.minusSeconds(60));
        scheduler.tick(now);
        assertEquals(List.of(), db.runs());
        assertEquals(now.plusSeconds(60), db.reload(check).nextRunAt());
        scheduler(BrowserMode.REMOTE).tick(now.plusSeconds(61));
        assertEquals("browser", onlyRun().checkType());
    }

    @Test
    void recordsAnExpiredRunAsMissed() {
        SyntheticCheck check = http(NOWHERE, 30, now.plusSeconds(3600));
        db.enqueue(check, now.minusSeconds(600), now.minusSeconds(540));
        scheduler.tick(now);
        assertEquals(List.of(), db.runs());
        assertEquals("missed", onlyResult(check).status());
        assertEquals("unknown", db.reload(check).currentStatus(), "a missed probe says nothing about the target");
        assertEquals(1, scheduler.missedTotal());
    }

    @Test
    void requeuesTheRunOfADeadExecutor() {
        SyntheticCheck check = http(NOWHERE, 600, now.plusSeconds(3600));
        CheckRun run = db.enqueue(check, now.minusSeconds(660), now.plusSeconds(240));
        db.claim(run, "dead-instance", now.minusSeconds(600));
        scheduler.tick(now);
        assertEquals(run.id(), onlyRun().id());
        assertEquals("queued", onlyRun().status());
        assertNull(onlyRun().claimedAt());
    }

    @Test
    void runsExpireAfterTheirIntervalButWithinFiveMinutes() {
        assertEquals(now.plusSeconds(30), RunLimits.expiry(now, 30));
        assertEquals(now.plusSeconds(300), RunLimits.expiry(now, 86400));
    }

    // ---- outcomes --------------------------------------------------------------------------------------------

    @Test
    void aCheckGoesDownAtTheThresholdAndRecoversOnce() throws Exception {
        AtomicInteger code = new AtomicInteger(500);
        server.createContext("/", exchange -> {
            exchange.sendResponseHeaders(code.get(), -1);
            exchange.close();
        });
        List<String> transitions = new ArrayList<>();
        RunFinisher finisher = finisher(t -> {
            transitions.add(t.toString());
            return null;
        });
        SyntheticCheck check = db.check("http", httpConfig(url()), 60, 2, now.minusSeconds(60));
        Executor executor = executor(finisher);
        List<String> states = new ArrayList<>();
        for (int i = 0; i < 5; i++) {
            if (i == 3) {
                code.set(200);
            }
            Instant at = now.plusSeconds(i * 61L);
            scheduler.tick(at);
            executor.executeBatch(at, HTTP, 1);
            SyntheticCheck state = db.reload(check);
            states.add(state.currentStatus() + " " + state.consecutiveFailures());
        }
        assertEquals(List.of("unknown 1", "down 2", "down 3", "up 0", "up 0"), states);
        assertEquals(2, transitions.size(), transitions::toString);
        assertEquals(5, db.results(check).size());
        assertEquals("status code 500", db.results(check).getLast().errorMessage());
        List<?> incidents = db.db.transaction(() -> db.db.main().jdbc().sql("SELECT resolved_at FROM check_incidents").query().listOfRows());
        assertEquals(1, incidents.size());
        assertTrue(db.db.transaction(() -> parts.get(CheckIncidentRepository.class).findOpenByCheck(check.id())).isEmpty());
        assertEquals(List.of("investigating", "resolved"), db.db.transaction(() -> db.db.main().jdbc().sql(
                "SELECT status FROM incident_updates ORDER BY id").query(String.class).list()));
    }

    @Test
    void anOutcomeCountsOnlyWhileTheClaimIsHeld() throws Exception {
        SyntheticCheck check = http(NOWHERE, 60, now.plusSeconds(3600));
        CheckRun run = db.enqueue(check, now, now.plusSeconds(60));
        db.claim(run, "owner-a", now);
        artifacts.beforeWrite = () -> assertEquals(1, db.results(check).size(), "the history row comes before the artifacts");
        Outcome down = new Outcome(ProbeResult.down(1, "boom").withArtifacts(new byte[]{1, 2}, "output"), "owner-a", now);

        assertFalse(quiet.finish(run, "owner-b", down));
        assertEquals("unknown", db.reload(check).currentStatus());
        assertEquals(List.of(), db.results(check));
        assertEquals(1, db.runs().size());
        assertEquals(Map.of(), artifacts.objects);

        assertTrue(quiet.finish(run, "owner-a", down));
        assertArrayEquals(new byte[]{1, 2}, artifacts.read(onlyResult(check).screenshotKey()));
        assertEquals("output", new String(artifacts.read(onlyResult(check).outputKey()), StandardCharsets.UTF_8));
        assertEquals(List.of(), db.runs());
    }

    @Test
    void aRunWhoseAlertsCannotBeStoredKeepsItsClaim() throws Exception {
        SyntheticCheck check = http(NOWHERE, 60, now.plusSeconds(3600));
        CheckRun run = db.enqueue(check, now, now.plusSeconds(60));
        db.claim(run, "owner", now);
        AtomicBoolean fails = new AtomicBoolean(true);
        AtomicInteger afterCommit = new AtomicInteger();
        RunFinisher finisher = finisher(transition -> {
            if (fails.get()) {
                throw new IOException("main DB unavailable");
            }
            return afterCommit::incrementAndGet;
        });
        Outcome down = new Outcome(ProbeResult.down(1, "boom"), "owner", now);

        Exception refused = assertThrows(Exception.class, () -> finisher.finish(run, "owner", down));
        assertTrue(refused.getMessage().contains("schedule monitor alerts: main DB unavailable"), refused.getMessage());
        assertEquals("unknown", db.reload(check).currentStatus());
        assertEquals("claimed", onlyRun().status());
        assertEquals(List.of(), db.results(check));

        fails.set(false);
        assertTrue(finisher.finish(run, "owner", down));
        assertEquals("down", db.reload(check).currentStatus());
        assertEquals(1, afterCommit.get());
    }

    @Test
    void probesTcpPorts() throws Exception {
        try (ServerSocket listener = new ServerSocket(0, 5, InetAddress.getLoopbackAddress())) {
            Thread.ofVirtual().start(() -> {
                while (true) {
                    try (Socket socket = listener.accept()) {
                        socket.getOutputStream().write("WELCOME traceway\n".getBytes(StandardCharsets.UTF_8));
                    } catch (IOException e) {
                        return;
                    }
                }
            });
            int closed;
            try (ServerSocket unused = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
                closed = unused.getLocalPort();
            }
            SyntheticCheck up = db.check("tcp", "{\"host\":\"127.0.0.1\",\"port\":" + listener.getLocalPort()
                    + ",\"expectContains\":\"WELCOME\"}", 60, 1, now);
            SyntheticCheck down = db.check("tcp", "{\"host\":\"127.0.0.1\",\"port\":" + closed + "}", 60, 1, now);
            scheduler.tick(now);
            executor(quiet).executeBatch(now, Set.of("http", "tcp"), 2);
            assertEquals("up", db.reload(up).currentStatus(), () -> db.results(up).toString());
            assertEquals("down", db.reload(down).currentStatus());
        }
    }

    // ---- handoff ---------------------------------------------------------------------------------------------

    @Test
    void aStoppingExecutorReturnsItsRunsAndLeavesOthersAlone() {
        AtomicInteger probes = countProbes();
        SyntheticCheck check = http(url(), 60, now.minusSeconds(60));
        SyntheticCheck browser = db.check("browser", "{\"script\":\"x\"}", 60, 1, now.plusSeconds(3600));
        scheduler.tick(now);
        Executor old = executor(quiet);
        assertEquals(1, old.claim(now, HTTP).claimed().size());
        old.batchDone();
        CheckRun remote = db.enqueue(browser, now, now.plusSeconds(60));
        db.claim(remote, "runner:west", now);

        old.stop(LONG);
        CheckRun mine = db.runs().getFirst();
        assertEquals("queued", mine.status());
        assertEquals(old.owner, mine.claimedBy());
        assertNull(mine.claimedAt());
        assertEquals("claimed", db.runs().getLast().status());

        old.executeBatch(now.plusSeconds(1), HTTP, 1);
        assertEquals(0, probes.get());

        executor(quiet).executeBatch(now.plusSeconds(10), HTTP, 1);
        scheduler.tick(now.plusSeconds(10));
        assertEquals("up", onlyResult(check).status());
    }

    @Test
    void stoppingWaitsForTheProbeUnderWayAndHandsTheNextOver() throws Exception {
        CountDownLatch started = new CountDownLatch(1);
        CountDownLatch finish = new CountDownLatch(1);
        AtomicInteger requests = holdFirstRequest(started, finish);
        List<SyntheticCheck> checks = List.of(http(url(), 30, now), http(url(), 30, now));
        scheduler.tick(now);
        Executor old = executor(quiet);
        CompletableFuture<Void> batch = async(() -> old.executeBatch(now, HTTP, 1));
        assertTrue(started.await(5, TimeUnit.SECONDS));
        CompletableFuture<Void> stop = async(() -> old.stop(LONG));
        while (!old.stopping()) {
            Thread.onSpinWait();
        }
        finish.countDown();
        stop.get(5, TimeUnit.SECONDS);
        batch.get(5, TimeUnit.SECONDS);
        assertEquals(1, requests.get());

        executor(quiet).executeBatch(now.plusSeconds(1), HTTP, 1);
        assertEquals(2, requests.get());
        checks.forEach(check -> assertEquals("up", onlyResult(check).status()));
    }

    @Test
    void stoppingKillsTheBrowserScriptUnderWayAndRecordsNothing() throws Exception {
        SyntheticCheck check = db.check("browser", "{\"script\":\"x\"}", 60, 1, now.plusSeconds(3600));
        db.enqueue(check, now, now.plusSeconds(60));
        CountDownLatch started = new CountDownLatch(1);
        CountDownLatch killed = new CountDownLatch(1);
        AtomicBoolean ended = new AtomicBoolean();
        Probe script = (ctx, _) -> {
            ctx.closeOnEnd(killed::countDown);
            started.countDown();
            awaitQuietly(killed);
            ended.set(true);
            return ProbeResult.down(0, "the test run exceeded its timeout and was killed");
        };
        Executor old = new Executor(db.db, parts.get(CheckRunRepository.class), parts.get(SyntheticCheckRepository.class),
                Map.of("browser", script), quiet, () -> { });
        CompletableFuture<Void> batch = async(() -> old.executeBatch(now, Set.of("browser"), 1));
        assertTrue(started.await(5, TimeUnit.SECONDS));

        old.stop(Duration.ofSeconds(1));
        assertTrue(ended.get(), "the process may end once stop returns");
        batch.get(5, TimeUnit.SECONDS);
        assertEquals(List.of(), db.results(check));
    }

    private static void awaitQuietly(CountDownLatch latch) {
        try {
            latch.await();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"still queued", "reclaimed", "already expired", "paused then resumed", "paused after release"})
    void aLateResultCountsUntilSomebodyElseClaims(String scenario) throws Exception {
        Instant at = scenario.equals("already expired") ? now.minusSeconds(60) : now;
        SyntheticCheck check = http(NOWHERE, 30, at);
        scheduler.tick(at);
        Executor old = executor(quiet);
        CheckRun run = old.claim(at, HTTP).claimed().getFirst().run();
        if (scenario.equals("paused then resumed")) {
            pause(check);
        }
        old.stop(Duration.ofMillis(500));
        if (scenario.equals("paused after release")) {
            pause(check);
        }
        switch (scenario) {
            case "still queued" -> assertEquals("queued", onlyRun().status());
            case "reclaimed" -> assertEquals(1, executor(quiet).claim(at, HTTP).claimed().size());
            default -> assertEquals("claimed", onlyRun().status(), "a run that must not be executed was requeued");
        }
        assertEquals(!scenario.equals("reclaimed"), quiet.finish(run, old.owner, new Outcome(ProbeResult.up(1), "embedded", at)));
    }

    @Test
    void stoppingEndsAClaimThatWaitsForTheDatabase() throws Exception {
        http(NOWHERE, 30, now);
        scheduler.tick(now);
        Executor old = executor(quiet);
        old.claim(now, HTTP);
        old.batchDone();
        CompletableFuture<Void> claim;
        try (Connection held = db.mainPool().getConnection()) {
            assertNotNull(held);
            claim = async(() -> old.executeBatch(now, HTTP, 1));
            while (db.mainPool().getHikariPoolMXBean().getThreadsAwaitingConnection() == 0) {
                Thread.sleep(1);
            }
            long started = System.nanoTime();
            old.stop(Duration.ofMillis(200));
            assertTrue(System.nanoTime() - started < TimeUnit.SECONDS.toNanos(1), "the release ignored its deadline");
            claim.get(1, TimeUnit.SECONDS);
        }
        assertEquals("claimed", onlyRun().status());
        old.stop(LONG);
        assertEquals("queued", onlyRun().status());
    }

    @Test
    void aSentPostIsNeverRepeated() throws Exception {
        CountDownLatch started = new CountDownLatch(1);
        CountDownLatch finish = new CountDownLatch(1);
        AtomicInteger requests = holdFirstRequest(started, finish);
        SyntheticCheck check = db.check("http", "{\"url\":\"" + url() + "\",\"method\":\"POST\"}", 60, 1, now);
        scheduler.tick(now);
        Executor old = executor(quiet);
        CompletableFuture<Void> batch = async(() -> old.executeBatch(now, HTTP, 1));
        assertTrue(started.await(5, TimeUnit.SECONDS));
        old.stop(Duration.ofMillis(250));
        executor(quiet).executeBatch(now.plusSeconds(1), HTTP, 1);
        finish.countDown();
        batch.get(5, TimeUnit.SECONDS);
        assertEquals(1, requests.get());
        assertEquals("up", onlyResult(check).status());
    }

    @Test
    void onlyProbesWithoutSideEffectsMayRepeat() {
        for (String method : List.of("", "get", "HEAD", "OPTIONS")) {
            assertTrue(Executor.mayRepeat(db.check("http", "{\"url\":\"" + NOWHERE + "\",\"method\":\"" + method + "\"}", 60, 1, now)), method);
        }
        assertFalse(Executor.mayRepeat(db.check("http", "{\"url\":\"" + NOWHERE + "\",\"method\":\"DELETE\"}", 60, 1, now)));
        assertFalse(Executor.mayRepeat(db.check("browser", "{\"script\":\"x\"}", 60, 1, now)));
        assertTrue(Executor.mayRepeat(db.check("tcp", "{\"host\":\"localhost\",\"port\":1}", 60, 1, now)));
    }

    // ---- helpers ---------------------------------------------------------------------------------------------

    private static final class Artifacts implements ObjectStore {
        private final Map<String, byte[]> objects = new java.util.concurrent.ConcurrentHashMap<>();
        private Runnable beforeWrite = () -> { };

        @Override
        public void write(String key, byte[] data) {
            beforeWrite.run();
            objects.put(key, data);
        }

        @Override
        public byte[] read(String key) {
            return objects.get(key);
        }

        @Override
        public void delete(String key) {
            objects.remove(key);
        }
    }

    private Scheduler scheduler(BrowserMode browsers) {
        return new Scheduler(db.db, parts.get(CheckResultRepository.class), parts.get(CheckRunRepository.class),
                parts.get(SyntheticCheckRepository.class), browsers, () -> { });
    }

    private RunFinisher finisher(RunFinisher.TransitionWriter alerts) {
        return finisher(parts, alerts);
    }

    static RunFinisher finisher(Parts parts, RunFinisher.TransitionWriter alerts) {
        return new RunFinisher(parts.db(), parts.get(SyntheticCheckRepository.class), parts.get(CheckRunRepository.class),
                parts.get(CheckIncidentRepository.class), parts.get(IncidentUpdateRepository.class), parts.get(CheckResultRepository.class),
                parts.get(ObjectStore.class), alerts);
    }

    private Executor executor(RunFinisher finisher) {
        return new Executor(db.db, parts.get(CheckRunRepository.class), parts.get(SyntheticCheckRepository.class),
                Map.of("http", new HttpProbe(true), "tcp", new TcpProbe(true)), finisher, () -> { });
    }

    private static CompletableFuture<Void> async(Runnable task) {
        return CompletableFuture.runAsync(task, r -> Thread.ofVirtual().start(r));
    }

    private AtomicInteger countProbes() {
        AtomicInteger count = new AtomicInteger();
        server.createContext("/", exchange -> {
            count.incrementAndGet();
            exchange.sendResponseHeaders(200, -1);
            exchange.close();
        });
        return count;
    }

    private AtomicInteger holdFirstRequest(CountDownLatch started, CountDownLatch finish) {
        AtomicInteger count = new AtomicInteger();
        server.createContext("/", exchange -> {
            // Desktop tools look for web servers by asking every port that opens.
            boolean probe = exchange.getRequestHeaders().containsKey("X-Traceway-Synthetics");
            if (probe && count.incrementAndGet() == 1) {
                started.countDown();
                try {
                    finish.await();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
            exchange.sendResponseHeaders(200, -1);
            exchange.close();
        });
        return count;
    }

    private String url() {
        return "http://127.0.0.1:" + server.getAddress().getPort() + "/";
    }

    private static String httpConfig(String url) {
        return "{\"url\":\"" + url + "\",\"method\":\"GET\",\"followRedirects\":true,\"assertions\":{}}";
    }

    private SyntheticCheck http(String url, int intervalSeconds, Instant nextRunAt) {
        return db.check("http", httpConfig(url), intervalSeconds, 1, nextRunAt);
    }

    private void pause(SyntheticCheck check) {
        db.db.transaction(() -> {
            parts.get(CheckRunRepository.class).pauseCheck(check.id());
            return null;
        });
    }

    private CheckRun onlyRun() {
        List<CheckRun> runs = db.runs();
        assertEquals(1, runs.size(), runs::toString);
        return runs.getFirst();
    }

    private com.tracewayapp.traceway.models.synthetics.CheckResult.Entry onlyResult(SyntheticCheck check) {
        var results = db.results(check);
        assertEquals(1, results.size(), results::toString);
        return results.getFirst();
    }
}
