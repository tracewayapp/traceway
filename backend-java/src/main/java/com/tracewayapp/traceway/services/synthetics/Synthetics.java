package com.tracewayapp.traceway.services.synthetics;

import com.tracewayapp.traceway.config.Log;
import com.tracewayapp.traceway.config.SyntheticsSettings;
import com.tracewayapp.traceway.config.SyntheticsSettings.BrowserMode;
import com.tracewayapp.traceway.db.Db;
import com.tracewayapp.traceway.models.synthetics.CheckType;
import com.tracewayapp.traceway.monitoring.Monitoring;
import com.tracewayapp.traceway.repositories.telemetry.CheckResultRepository;
import com.tracewayapp.traceway.repositories.transactional.CheckRunRepository;
import com.tracewayapp.traceway.repositories.transactional.SyntheticCheckRepository;
import com.tracewayapp.traceway.repositories.transactional.SyntheticRunnerRepository;
import com.tracewayapp.traceway.services.synthetics.browser.BrowserException;
import com.tracewayapp.traceway.services.synthetics.browser.Playwright;
import com.tracewayapp.traceway.services.synthetics.browser.Sandbox;
import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;
import org.springframework.stereotype.Service;

/**
 * The monitor engine: a scheduler that queues due runs in the main database and executors that claim them. Runs live in
 * the queue only until they are finished; their results are telemetry. A failed probe is a result, so nothing is retried.
 */
@Service
public class Synthetics implements SyntheticsHealth {
    private static final Set<String> FAST_TYPES = Set.of(CheckType.HTTP, CheckType.TCP);
    private static final Set<String> BROWSER_TYPES = Set.of(CheckType.BROWSER);
    private static final Duration RUNNER_ONLINE_WINDOW = Duration.ofMinutes(2);

    private final Db db;
    private final CheckResultRepository checkResultRepository;
    private final CheckRunRepository checkRunRepository;
    private final SyntheticCheckRepository syntheticCheckRepository;
    private final SyntheticRunnerRepository syntheticRunnerRepository;
    private final SyntheticsSettings settings;
    private final RunFinisher finisher;
    private final WakeSignal fastRuns = new WakeSignal();
    private final WakeSignal browserRuns = new WakeSignal();
    private final WakeSignal remoteRuns = new WakeSignal();
    private final Scheduler scheduler;
    private volatile Executor executor;

    Synthetics(Db db, CheckResultRepository checkResultRepository, CheckRunRepository checkRunRepository,
            SyntheticCheckRepository syntheticCheckRepository, SyntheticRunnerRepository syntheticRunnerRepository,
            SyntheticsSettings settings, RunFinisher finisher) {
        this.db = db;
        this.checkResultRepository = checkResultRepository;
        this.checkRunRepository = checkRunRepository;
        this.syntheticCheckRepository = syntheticCheckRepository;
        this.syntheticRunnerRepository = syntheticRunnerRepository;
        this.settings = settings;
        this.finisher = finisher;
        this.scheduler = new Scheduler(db, checkResultRepository, checkRunRepository, syntheticCheckRepository,
                settings.browserMode(), this::wake);
    }

    /** Signalled when browser runs may be waiting for a remote runner. */
    public WakeSignal remoteRuns() {
        return remoteRuns;
    }

    /** Makes the executors and waiting remote runners look at the queue now. Call it after the commit. */
    public void wake() {
        fastRuns.signal();
        browserRuns.signal();
        remoteRuns.signal();
    }

    // ---- lifecycle -------------------------------------------------------------------------------------------

    public void start() {
        Sandbox sandbox = checkSetup();
        Map<String, Probe> probes = new HashMap<>(Map.of(CheckType.HTTP, new HttpProbe(settings.privateTargets()),
                CheckType.TCP, new TcpProbe(settings.privateTargets())));
        if (settings.browserMode() == BrowserMode.EMBEDDED) {
            probes.put(CheckType.BROWSER, new BrowserProbe(new Playwright(settings.playwright(), sandbox)));
        }
        executor = new Executor(db, checkRunRepository, syntheticCheckRepository, probes, finisher, this::wake);
        Log.info("Starting synthetics scheduler (interval: %ds, browser mode: %s, sandbox: %s)", settings.poll().toSeconds(),
                settings.browserMode(), sandbox);
        loop("synthetics-scheduler", new WakeSignal(), true,
                () -> Monitoring.runTask("synthetics.schedule", () -> scheduler.tick(Instant.now())));
        loop("synthetics-executor", fastRuns, false,
                () -> executor.executeBatch(Instant.now(), FAST_TYPES, settings.httpConcurrency()));
        if (settings.browserMode() == BrowserMode.EMBEDDED) {
            loop("synthetics-browser-executor", browserRuns, false,
                    () -> executor.executeBatch(Instant.now(), BROWSER_TYPES, settings.browserConcurrency()));
        }
    }

    /** Refuses to start where every browser run would fail; returns the sandbox embedded runs use. */
    private Sandbox checkSetup() {
        if (settings.browserMode() == BrowserMode.REMOTE && settings.runnerSecret().isEmpty()) {
            throw new IllegalStateException(
                    "SYNTHETICS_BROWSER_MODE=remote requires SYNTHETICS_RUNNER_SECRET so runners can authenticate");
        }
        if (settings.browserMode() != BrowserMode.EMBEDDED) {
            return Sandbox.OFF;
        }
        if (settings.cloudMode()) {
            throw new IllegalStateException("SYNTHETICS_BROWSER_MODE=embedded is not allowed in cloud mode: browser checks would "
                    + "execute user-authored scripts on the API host. Use SYNTHETICS_BROWSER_MODE=remote with a runner fleet");
        }
        try {
            Playwright.validate(settings.playwright());
        } catch (BrowserException e) {
            throw new IllegalStateException("SYNTHETICS_BROWSER_MODE=embedded but the Playwright harness is unusable ("
                    + e.getMessage() + "); use the ghcr.io/tracewayapp/traceway:browser image or point "
                    + "SYNTHETICS_PLAYWRIGHT_DIR at a directory with @playwright/test installed", e);
        }
        try {
            return Sandbox.resolve(settings.sandbox(), settings.playwright().toAbsolutePath());
        } catch (BrowserException e) {
            throw new IllegalStateException("SYNTHETICS_BROWSER_SANDBOX=" + settings.sandbox() + " is unusable: " + e.getMessage()
                    + "; install bubblewrap or set SYNTHETICS_BROWSER_SANDBOX=off to accept unconfined check scripts", e);
        }
    }

    /** Runs a task on every poll and wakeup until the executor stops; the queue is checked at once, schedules after a poll. */
    private void loop(String name, WakeSignal signal, boolean waitFirst, Runnable task) {
        Thread.ofVirtual().name(name).start(() -> {
            try {
                boolean wait = waitFirst;
                while (!executor.stopping()) {
                    if (wait) {
                        signal.await(settings.poll());
                    }
                    wait = true;
                    if (!executor.stopping()) {
                        runGuarded(name, task);
                    }
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        });
    }

    private static void runGuarded(String name, Runnable task) {
        try {
            task.run();
        } catch (RuntimeException e) {
            Log.error(name + " failed", e);
        }
    }

    /** Hands runs in progress to the next process. Returns within the budget. */
    public void stop(Duration budget) {
        Executor running = executor;
        if (running != null) {
            running.stop(budget);
        }
    }

    // ---- health ----------------------------------------------------------------------------------------------

    @Override
    public Stats snapshot() {
        return db.transaction(() -> {
            CheckRunRepository.Counts counts = checkRunRepository.countsForHealth();
            Instant now = Instant.now();
            long oldest = checkRunRepository.oldestQueued()
                    .map(run -> Math.max(0, Duration.between(run.scheduledFor(), now).toSeconds())).orElse(0L);
            return new Stats(settings.browserMode().toString(), counts.queuedCount(), counts.claimedCount(), oldest,
                    syntheticCheckRepository.countDownAll(),
                    syntheticRunnerRepository.countOnline(now.minus(RUNNER_ONLINE_WINDOW)),
                    finisher.executedTotal(), scheduler.missedTotal());
        });
    }
}
