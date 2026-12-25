package com.tracewayapp.traceway.services.synthetics;

import com.tracewayapp.traceway.app.bindings.MonitorDatabase;
import com.tracewayapp.traceway.config.Config;
import com.tracewayapp.traceway.config.Storage;
import com.tracewayapp.traceway.config.SyntheticsSettings;
import com.tracewayapp.traceway.dto.synthetics.RunnerJobsResponse.Job;
import com.tracewayapp.traceway.dto.synthetics.RunnerResultRequest;
import com.tracewayapp.traceway.error.ApiException;
import com.tracewayapp.traceway.models.synthetics.CheckRun;
import com.tracewayapp.traceway.models.synthetics.CheckType;
import com.tracewayapp.traceway.models.synthetics.SyntheticCheck;
import com.tracewayapp.traceway.models.synthetics.SyntheticRunner;
import com.tracewayapp.traceway.storage.LocalStore;
import com.tracewayapp.traceway.storage.ObjectStore;
import java.io.IOException;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

@Timeout(20)
class RunnerServiceTest {
    private static final SyntheticRunner RUNNER = runner("one");

    private MonitorDatabase db;

    @BeforeEach
    void open(@TempDir Path dir) throws IOException {
        db = new MonitorDatabase(dir);
        db.parts.with(ObjectStore.class, new LocalStore(dir.resolve("storage").toString()));
    }

    @AfterEach
    void close() {
        db.close();
    }

    private static SyntheticRunner runner(String name) {
        return new SyntheticRunner(1, name, "1", Instant.EPOCH, Instant.EPOCH);
    }

    private RunnerService service(String browserMode) {
        Map<String, String> env = Map.of("SYNTHETICS_BROWSER_MODE", browserMode);
        SyntheticsSettings settings = new Config(Storage.SQLITE, name -> env.getOrDefault(name, "")).synthetics();
        return db.parts.with(SyntheticsSettings.class, settings).get(RunnerService.class);
    }

    private CheckRun queued() {
        SyntheticCheck check = db.check(CheckType.BROWSER, "{\"script\":\"test\"}", 60, 1, Instant.now());
        Instant now = Instant.now();
        return db.enqueue(check, now, now.plusSeconds(60));
    }

    @Test
    void aPollWaitsForARunWithoutAConnection() throws Exception {
        RunnerService service = service("remote");
        CompletableFuture<List<Job>> poll = CompletableFuture.supplyAsync(() -> {
            try {
                return service.poll(RUNNER, 1, () -> false);
            } catch (InterruptedException e) {
                throw new IllegalStateException(e);
            }
        });
        Thread.sleep(500);
        assertFalse(poll.isDone());
        assertEquals(0, db.mainPool().getHikariPoolMXBean().getActiveConnections());
        CheckRun run = queued();
        db.parts.get(Synthetics.class).wake();
        assertEquals(List.of(new Job(run.id(), run.checkId(), 5, "test", null)), poll.get(5, TimeUnit.SECONDS));
        assertEquals("runner:one", db.runs().getFirst().claimedBy());
    }

    @Test
    void aRunnerThatIsGoneClaimsNothing() throws Exception {
        RunnerService service = service("remote");
        AtomicBoolean asked = new AtomicBoolean();
        assertEquals(List.of(), service.poll(RUNNER, 1, () -> {
            queued();
            asked.set(true);
            return true;
        }));
        assertTrue(asked.get());
        assertEquals("queued", db.runs().getFirst().status());
    }

    @Test
    void onlyTheRunnerThatClaimedARunMayFinishIt() throws Exception {
        RunnerService service = service("remote");
        CheckRun run = queued();
        assertEquals(1, service.poll(RUNNER, 5, () -> false).size());
        RunnerResultRequest down = new RunnerResultRequest("down", 12, "broken", "no base64!", " output ");
        assertFalse(service.finish(runner("two"), run.id(), down));
        assertTrue(service.finish(RUNNER, run.id(), down));
        assertFalse(service.finish(RUNNER, run.id(), down));
        assertEquals(List.of(), db.runs());
    }

    @Test
    void refusesRunnersInAnotherMode() {
        RunnerService service = service("embedded");
        assertEquals(403, assertThrows(ApiException.class, () -> service.poll(RUNNER, 1, () -> false)).status());
    }
}
