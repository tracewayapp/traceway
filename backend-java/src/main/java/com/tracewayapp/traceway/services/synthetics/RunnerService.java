package com.tracewayapp.traceway.services.synthetics;

import com.tracewayapp.traceway.config.Log;
import com.tracewayapp.traceway.config.SyntheticsSettings;
import com.tracewayapp.traceway.config.SyntheticsSettings.BrowserMode;
import com.tracewayapp.traceway.db.Db;
import com.tracewayapp.traceway.dto.synthetics.RunnerJobsResponse.Job;
import com.tracewayapp.traceway.dto.synthetics.RunnerResultRequest;
import com.tracewayapp.traceway.error.ApiException;
import com.tracewayapp.traceway.json.RawJson;
import com.tracewayapp.traceway.lifecycle.ShutdownClock;
import com.tracewayapp.traceway.models.synthetics.BrowserCheckConfig;
import com.tracewayapp.traceway.models.synthetics.CheckRun;
import com.tracewayapp.traceway.models.synthetics.CheckStatus;
import com.tracewayapp.traceway.models.synthetics.CheckType;
import com.tracewayapp.traceway.models.synthetics.SyntheticCheck;
import com.tracewayapp.traceway.models.synthetics.SyntheticRunner;
import com.tracewayapp.traceway.repositories.transactional.CheckRunRepository;
import com.tracewayapp.traceway.repositories.transactional.SyntheticCheckRepository;
import com.tracewayapp.traceway.storage.ObjectStore;
import com.tracewayapp.traceway.util.Strings;
import com.tracewayapp.traceway.util.Utf8;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.function.BooleanSupplier;
import org.springframework.stereotype.Service;
import tools.jackson.core.JacksonException;

/** Hands browser runs to the remote runners and takes their results. */
@Service
public class RunnerService {
    private static final Duration POLL_WINDOW = Duration.ofSeconds(25);
    private static final Duration POLL_RECHECK = Duration.ofSeconds(2);
    private static final int MAX_JOBS = 5;
    private static final int MAX_OUTPUT_BYTES = 16 << 10;

    private final Db db;
    private final CheckRunRepository checkRunRepository;
    private final SyntheticCheckRepository syntheticCheckRepository;
    private final ObjectStore objectStore;
    private final Synthetics synthetics;
    private final SyntheticsSettings settings;
    private final RunFinisher runFinisher;
    private final ShutdownClock shutdownClock;

    RunnerService(Db db, CheckRunRepository checkRunRepository, SyntheticCheckRepository syntheticCheckRepository,
            ObjectStore objectStore, Synthetics synthetics, SyntheticsSettings settings, RunFinisher runFinisher,
            ShutdownClock shutdownClock) {
        this.db = db;
        this.checkRunRepository = checkRunRepository;
        this.syntheticCheckRepository = syntheticCheckRepository;
        this.objectStore = objectStore;
        this.synthetics = synthetics;
        this.settings = settings;
        this.runFinisher = runFinisher;
        this.shutdownClock = shutdownClock;
    }

    /**
     * Claims runs for a runner, waiting for some while there are none. Only the claims themselves are in a transaction, so
     * waiting runners hold no connection. Returns nothing after the window, on shutdown and when the runner is gone.
     */
    public List<Job> poll(SyntheticRunner runner, int wanted, BooleanSupplier runnerGone) throws InterruptedException {
        // In embedded mode this process executes the runs; a stray runner would execute them in another environment.
        if (settings.browserMode() != BrowserMode.REMOTE) {
            throw ApiException.forbidden("This instance is not in remote browser mode (SYNTHETICS_BROWSER_MODE=remote).");
        }
        String owner = owner(runner);
        int limit = Math.clamp(wanted, 1, MAX_JOBS);
        long deadline = System.nanoTime() + POLL_WINDOW.toNanos();
        List<Job> jobs = claim(owner, limit);
        while (jobs.isEmpty() && !shutdownClock.shuttingDown()) {
            long left = deadline - System.nanoTime();
            if (left <= 0) {
                break;
            }
            synthetics.remoteRuns().await(Duration.ofNanos(Math.min(left, POLL_RECHECK.toNanos())));
            if (runnerGone.getAsBoolean()) {
                // Pass the wakeup on: what this poll would claim now, nobody would execute.
                synthetics.remoteRuns().signal();
                break;
            }
            jobs = claim(owner, limit);
        }
        return jobs;
    }

    /** Names are unique and survive a restart of the runner, so claims are kept under them. */
    private static String owner(SyntheticRunner runner) {
        return "runner:" + runner.name();
    }

    private List<Job> claim(String owner, int limit) {
        Instant now = Instant.now();
        return db.transaction(() -> {
            List<Job> jobs = new ArrayList<>();
            for (CheckRun run : checkRunRepository.findClaimable(Set.of(CheckType.BROWSER), now, limit)) {
                if (checkRunRepository.claim(run.id(), owner, now)) {
                    syntheticCheckRepository.findById(run.checkId()).flatMap(check -> job(run, check)).ifPresent(jobs::add);
                }
            }
            return jobs;
        });
    }

    /** Empty for a configuration no runner could do anything with. */
    private static Optional<Job> job(CheckRun run, SyntheticCheck check) {
        try {
            BrowserCheckConfig config = RawJson.decode(check.config(), BrowserCheckConfig.class);
            return Optional.of(new Job(run.id(), check.id(), check.timeoutSeconds(), config.script(), config.env()));
        } catch (JacksonException e) {
            return Optional.empty();
        }
    }

    /**
     * Stores what a runner found.
     *
     * @return false for a run that is gone or belongs to another runner by now: it was finished already
     * @throws Exception when the main database cannot store the run; the claim stays, so that the runner can try again
     */
    public boolean finish(SyntheticRunner runner, int runId, RunnerResultRequest request) throws Exception {
        String owner = owner(runner);
        Optional<CheckRun> claimed = checkRunRepository.findById(runId).filter(run -> owner.equals(run.claimedBy()));
        if (claimed.isEmpty()) {
            return false;
        }
        CheckRun run = claimed.get();
        Instant now = Instant.now();
        boolean down = request.status().equals(CheckStatus.DOWN);
        String screenshotKey = "";
        String outputKey = "";
        if (down) {
            String prefix = "synthetics/" + run.projectId() + "/" + run.checkId() + "/" + unixNanos(now);
            byte[] output = Utf8.tail(Strings.trimSpace(request.outputTail()), MAX_OUTPUT_BYTES).getBytes(StandardCharsets.UTF_8);
            screenshotKey = store(prefix + ".png", image(request.screenshotBase64()), "screenshot", runId);
            outputKey = store(prefix + ".log", output, "output", runId);
        }
        ProbeResult result = new ProbeResult(!down, request.latencyMs(), 0, request.errorMessage(), -1, null, "");
        return runFinisher.finish(run, owner, new Outcome(result, runner.name(), now, screenshotKey, outputKey));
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
