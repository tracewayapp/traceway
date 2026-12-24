package com.tracewayapp.traceway.monitors.api;

import com.tracewayapp.traceway.app.App;
import com.tracewayapp.traceway.config.Log;
import com.tracewayapp.traceway.db.Db;
import com.tracewayapp.traceway.http.Ctx;
import com.tracewayapp.traceway.http.HttpException;
import com.tracewayapp.traceway.http.binding.Binder;
import com.tracewayapp.traceway.json.RawJson;
import com.tracewayapp.traceway.monitors.RunnerAuth;
import com.tracewayapp.traceway.monitors.engine.Outcome;
import com.tracewayapp.traceway.monitors.engine.ProbeResult;
import com.tracewayapp.traceway.monitors.engine.Synthetics;
import com.tracewayapp.traceway.monitors.engine.SyntheticsSettings.BrowserMode;
import com.tracewayapp.traceway.monitors.model.BrowserCheckConfig;
import com.tracewayapp.traceway.monitors.model.CheckRun;
import com.tracewayapp.traceway.monitors.model.CheckStatus;
import com.tracewayapp.traceway.monitors.model.CheckType;
import com.tracewayapp.traceway.monitors.model.SyntheticCheck;
import com.tracewayapp.traceway.monitors.store.CheckRunRepository;
import com.tracewayapp.traceway.monitors.store.SyntheticCheckRepository;
import com.tracewayapp.traceway.storage.ObjectStore;
import com.tracewayapp.traceway.util.GoBytes;
import jakarta.inject.Inject;
import jakarta.inject.Singleton;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Hands browser runs to remote runners and takes their results. Not under {@code Transactional}: a poll waits for up to
 * 25 seconds, and the SQLite main database has a single connection.
 */
@Singleton
public final class SyntheticRunnerController {
    private static final Duration POLL_WINDOW = Duration.ofSeconds(25);
    private static final Duration POLL_RECHECK = Duration.ofSeconds(2);
    private static final int MAX_JOBS = 5;
    private static final int MAX_RESULT_BYTES = 6 << 20;
    private static final int MAX_OUTPUT_BYTES = 16 << 10;

    private final Db db;
    private final CheckRunRepository checkRunRepository;
    private final SyntheticCheckRepository syntheticCheckRepository;
    private final ObjectStore objectStore;
    private final Synthetics synthetics;
    private final App app;

    @Inject
    public SyntheticRunnerController(Db db, CheckRunRepository checkRunRepository,
            SyntheticCheckRepository syntheticCheckRepository, ObjectStore objectStore, Synthetics synthetics, App app) {
        this.db = db;
        this.checkRunRepository = checkRunRepository;
        this.syntheticCheckRepository = syntheticCheckRepository;
        this.objectStore = objectStore;
        this.synthetics = synthetics;
        this.app = app;
    }

    record PollRequest(int maxJobs) {}

    record Job(int runId, int checkId, int timeoutSeconds, String script, Map<String, String> env) {}

    record ResultRequest(String status, double latencyMs, String errorMessage, String screenshotBase64, String outputTail) {}

    // ---- poll ------------------------------------------------------------------------------------------------

    public void poll(Ctx c) throws InterruptedException {
        // In embedded mode this process executes the runs; a stray runner would execute them in another environment.
        if (synthetics.settings().browserMode() != BrowserMode.REMOTE) {
            throw HttpException.forbidden("This instance is not in remote browser mode (SYNTHETICS_BROWSER_MODE=remote).");
        }
        int maxJobs = Math.clamp(requestedJobs(c), 1, MAX_JOBS);
        String owner = owner(c);
        long deadline = System.nanoTime() + POLL_WINDOW.toNanos();
        List<Job> jobs = claim(owner, maxJobs);
        while (jobs.isEmpty() && !app.shuttingDown()) {
            long left = deadline - System.nanoTime();
            if (left <= 0) {
                break;
            }
            synthetics.remoteRuns().await(Duration.ofNanos(Math.min(left, POLL_RECHECK.toNanos())));
            if (c.clientGone()) {
                // Pass the wakeup on: what this poll would claim now, nobody would execute.
                synthetics.remoteRuns().signal();
                return;
            }
            jobs = claim(owner, maxJobs);
        }
        c.json(200, Map.of("jobs", jobs));
    }

    private static int requestedJobs(Ctx c) {
        try {
            return c.bindJson(PollRequest.class).maxJobs();
        } catch (Binder.BindException e) {
            if ("EOF".equals(e.getMessage())) {
                return 1;
            }
            throw HttpException.badRequest("Invalid request body");
        }
    }

    private List<Job> claim(String owner, int limit) {
        Instant now = Instant.now();
        return db.transaction(tx -> {
            List<Job> jobs = new ArrayList<>();
            for (CheckRun run : checkRunRepository.findClaimable(tx, Set.of(CheckType.BROWSER), now, limit)) {
                if (!checkRunRepository.claim(tx, run.id(), owner, now)) {
                    continue;
                }
                SyntheticCheck check = syntheticCheckRepository.findById(tx, run.checkId()).orElse(null);
                if (check == null) {
                    continue;
                }
                try {
                    BrowserCheckConfig cfg = RawJson.decode(check.config(), BrowserCheckConfig.class);
                    jobs.add(new Job(run.id(), check.id(), check.timeoutSeconds(), cfg.script(), cfg.env()));
                } catch (IOException e) {
                    // Nothing a runner could do with it.
                }
            }
            return jobs;
        });
    }

    /** Names are unique and survive a restart of the runner, so claims are kept under them. */
    private static String owner(Ctx c) {
        return "runner:" + RunnerAuth.runner(c).name();
    }

    // ---- result ----------------------------------------------------------------------------------------------

    /** A run that is gone or belongs to another runner by now was finished already: its result is dropped with a 200. */
    public void result(Ctx c) throws Exception {
        int runId = Requests.id(c, "runId", "Invalid run id");
        c.limitBody(MAX_RESULT_BYTES);
        ResultRequest request = Requests.body(c, ResultRequest.class);
        boolean down = request.status().equals(CheckStatus.DOWN);
        if (!down && !request.status().equals(CheckStatus.UP)) {
            throw HttpException.invalid("Status must be up or down.");
        }
        String owner = owner(c);
        CheckRun run = db.transaction(tx -> checkRunRepository.findById(tx, runId)).orElse(null);
        if (run == null || !owner.equals(run.claimedBy())) {
            c.json(200, Map.of("accepted", false));
            return;
        }
        Instant now = Instant.now();
        String screenshotKey = "";
        String outputKey = "";
        if (down) {
            String prefix = "synthetics/" + run.projectId() + "/" + run.checkId() + "/" + unixNanos(now);
            screenshotKey = store(prefix + ".png", image(request.screenshotBase64()), "screenshot", runId);
            outputKey = store(prefix + ".log", GoBytes.tail(request.outputTail().strip(), MAX_OUTPUT_BYTES).getBytes(StandardCharsets.UTF_8),
                    "output", runId);
        }
        ProbeResult result = new ProbeResult(!down, request.latencyMs(), 0, request.errorMessage(), -1, null, "");
        c.json(200, Map.of("accepted", synthetics.finisher().finish(run, owner,
                new Outcome(result, RunnerAuth.runner(c).name(), now, screenshotKey, outputKey))));
    }

    private static byte[] image(String base64) {
        try {
            return Base64.getDecoder().decode(base64);
        } catch (IllegalArgumentException e) {
            return new byte[0];
        }
    }

    /** Returns the key, or an empty one when there is nothing to store or it could not be stored. */
    private String store(String key, byte[] data, String what, int runId) {
        if (data.length == 0) {
            return "";
        }
        try {
            objectStore.write(key, data);
            return key;
        } catch (IOException e) {
            Log.error("failed to store runner " + what + " (run=" + runId + ")", e);
            return "";
        }
    }

    private static long unixNanos(Instant at) {
        return Math.addExact(Math.multiplyExact(at.getEpochSecond(), 1_000_000_000L), at.getNano());
    }
}
