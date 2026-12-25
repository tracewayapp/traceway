package com.tracewayapp.traceway.runner;

import com.tracewayapp.traceway.monitoring.Monitoring;
import com.tracewayapp.traceway.net.CallContext;
import com.tracewayapp.traceway.net.Dns;
import com.tracewayapp.traceway.services.synthetics.browser.BrowserException;
import com.tracewayapp.traceway.services.synthetics.browser.Playwright;
import com.tracewayapp.traceway.services.synthetics.browser.Sandbox;
import java.io.IOException;
import java.time.Duration;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.SynchronousQueue;

/**
 * The remote runner, a program of its own: it polls a Traceway instance in remote browser mode for browser runs,
 * executes them with the local Playwright and reports the results. It only opens connections to the server, so it also
 * works behind NAT.
 */
public final class Runner {
    static final String VERSION = "1.0.0";
    private static volatile int exitCode;
    private static final Duration POLL_RETRY = Duration.ofSeconds(5);
    private static final Duration REPORT_RETRY = Duration.ofSeconds(2);
    private static final int REPORT_ATTEMPTS = 3;

    private final RunnerConfig config;
    private final Playwright playwright;
    private final RunnerClient client;
    private final SynchronousQueue<RunnerClient.Job> jobs = new SynchronousQueue<>();
    private final List<Thread> workers = new ArrayList<>();
    /** What is going on right now, to be ended by {@link #stop}. */
    private final Set<CallContext> active = ConcurrentHashMap.newKeySet();
    private final Thread poller = Thread.ofPlatform().name("poll").unstarted(this::pollLoop);
    private volatile boolean stopping;

    Runner(RunnerConfig config, Sandbox sandbox) {
        this.config = config;
        this.playwright = new Playwright(config.harnessPath(), sandbox);
        this.client = new RunnerClient(config);
    }

    public static void main(String[] args) {
        Dns.configure();
        RunnerConfig config = null;
        try {
            config = RunnerConfig.from(System.getenv());
            Playwright.validate(config.harnessPath());
        } catch (IllegalArgumentException e) {
            exit(e.getMessage());
        } catch (BrowserException e) {
            exit("Playwright harness unusable at " + config.harness() + ": " + e.getMessage()
                    + "\nSet it up with:\n  npm init -y && npm i @playwright/test && npx playwright install chromium\n"
                    + "or point SYNTHETICS_PLAYWRIGHT_DIR at an existing harness.");
        }
        Sandbox sandbox = null;
        try {
            sandbox = Sandbox.resolve(config.sandbox(), config.harnessPath().toAbsolutePath().normalize());
        } catch (BrowserException e) {
            exit("SYNTHETICS_BROWSER_SANDBOX=" + config.sandbox() + " is unusable: " + e.getMessage()
                    + "\nInstall bubblewrap (apt install bubblewrap / dnf install bubblewrap), or set "
                    + "SYNTHETICS_BROWSER_SANDBOX=off to accept unconfined check scripts.");
        }
        if (sandbox == Sandbox.OFF) {
            say("%s", "WARNING: check scripts run unconfined. They can read this host's filesystem and process table, including "
                    + "this runner's own secret, and they can see each other's runs. Install bubblewrap and set "
                    + "SYNTHETICS_BROWSER_SANDBOX=bwrap before pointing this runner at a shared instance.");
        }
        if (!config.monitoring().isEmpty()) {
            try {
                Monitoring.setup(config.monitoring(), config.name(), VERSION);
                say("self-monitoring enabled (server name: %s)", config.name());
            } catch (IllegalArgumentException e) {
                say("self-monitoring disabled: %s", e.getMessage());
            }
        }
        Runner runner = new Runner(config, sandbox);
        Runtime.getRuntime().addShutdownHook(Thread.ofPlatform().name("shutdown").unstarted(() -> {
            runner.stop();
            // Being asked to stop is no failure: without this the JVM would end with the signal's 143.
            Runtime.getRuntime().halt(exitCode);
        }));
        say("traceway-runner %s (%s): polling %s (workers: %d, harness: %s, sandbox: %s)", VERSION, config.name(),
                config.baseUrl(), config.workers(), config.harness(), sandbox);
        runner.start();
    }

    private static final DateTimeFormatter STAMP = DateTimeFormatter.ofPattern("yyyy/MM/dd HH:mm:ss");

    private static void say(String format, Object... args) {
        System.err.println(LocalDateTime.now().format(STAMP) + " " + format.formatted(args));
    }

    private static void exit(String message) {
        say("%s", message);
        exitCode = 1;
        System.exit(exitCode);
    }

    void start() {
        for (int i = 0; i < config.workers(); i++) {
            workers.add(Thread.ofPlatform().name("worker-" + i).start(this::work));
        }
        poller.start();
    }

    /** Ends the poll and the browser runs under way; the server hands those out again. */
    void stop() {
        stopping = true;
        poller.interrupt();
        workers.forEach(Thread::interrupt);
        active.forEach(CallContext::cancel);
        try {
            poller.join(Duration.ofSeconds(5));
            for (Thread worker : workers) {
                worker.join(Duration.ofSeconds(5));
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        say("traceway-runner stopped");
        Monitoring.shutdown(Duration.ofSeconds(5));
    }

    // ---- polling ---------------------------------------------------------------------------------------------

    private void pollLoop() {
        while (!stopping) {
            try {
                for (RunnerClient.Job job : within(RunnerClient.POLL_TIMEOUT, client::poll)) {
                    jobs.put(job);
                }
            } catch (RunnerClient.RejectedException e) {
                // Not from this thread's stack: the shutdown hook waits for the poll to end.
                Thread.ofPlatform().start(() -> exit(e.getMessage()));
                return;
            } catch (IOException e) {
                if (stopping) {
                    return;
                }
                say("poll failed: %s (retrying in 5s)", e.getMessage());
                if (!pause(POLL_RETRY)) {
                    return;
                }
            } catch (InterruptedException e) {
                return;
            }
        }
    }

    // ---- executing -------------------------------------------------------------------------------------------

    private void work() {
        while (!stopping) {
            RunnerClient.Job job;
            try {
                job = jobs.take();
            } catch (InterruptedException e) {
                return;
            }
            try {
                Monitoring.runTask("browser_run", () -> execute(job));
            } catch (RuntimeException e) {
                // One broken run must not cost the worker.
                say("run %d (check %d): panicked: %s", job.runId(), job.checkId(), e);
            }
        }
    }

    private void execute(RunnerClient.Job job) {
        Duration timeout = Duration.ofSeconds(job.timeoutSeconds() < 5 || job.timeoutSeconds() > 120 ? 60 : job.timeoutSeconds());
        Monitoring.setAttribute("check_id", job.checkId());
        Monitoring.setAttribute("run_id", job.runId());
        say("run %d (check %d): executing", job.runId(), job.checkId());
        long started = System.nanoTime();
        RunnerClient.Result result;
        try {
            result = result(within(timeout, ctx -> playwright.run(ctx, job.script(), job.env(), timeout)), started);
        } catch (BrowserException e) {
            result = new RunnerClient.Result("down", millisSince(started), "browser run failed to start: " + e.getMessage(),
                    "", "");
            if (!stopping) {
                Monitoring.captureOnSpan("browser run %d (check %d) failed to start".formatted(job.runId(), job.checkId()), e);
            }
        }
        if (stopping) {
            // Killed with the runner, which says nothing about the site. The server gives the run to somebody else.
            say("run %d (check %d): stopped", job.runId(), job.checkId());
            return;
        }
        say("run %d (check %d): %s", job.runId(), job.checkId(), result.status());
        Monitoring.setAttribute("status", result.status());
        report(job, result);
    }

    private static RunnerClient.Result result(Playwright.Result run, long started) {
        double latency = run.durationMs() > 0 ? run.durationMs() : millisSince(started);
        if (run.passed()) {
            return new RunnerClient.Result("up", latency, "", "", "");
        }
        return new RunnerClient.Result("down", latency, run.error(),
                run.screenshot() == null ? "" : Base64.getEncoder().encodeToString(run.screenshot()), run.output());
    }

    private static double millisSince(long started) {
        return (System.nanoTime() - started) / 1000 / 1000.0;
    }

    /** Tries a few times; after that the server gives the run to somebody else and would drop the result anyway. */
    private void report(RunnerClient.Job job, RunnerClient.Result result) {
        IOException last = null;
        for (int attempt = 0; attempt < REPORT_ATTEMPTS && !stopping; attempt++) {
            if (attempt > 0 && !pause(REPORT_RETRY)) {
                break;
            }
            try {
                within(RunnerClient.RESULT_TIMEOUT, ctx -> {
                    client.report(ctx, job.runId(), result);
                    return null;
                });
                return;
            } catch (IOException e) {
                last = e;
            }
        }
        if (last == null) {
            last = new IOException("the runner is stopping");
        }
        say("run %d: failed to report result: %s", job.runId(), last.getMessage());
        Monitoring.captureOnSpan("failed to report result for run %d (check %d)".formatted(job.runId(), job.checkId()), last);
    }

    // ---- stopping --------------------------------------------------------------------------------------------

    @FunctionalInterface
    private interface Operation<T, X extends Exception> {
        T run(CallContext ctx) throws X;
    }

    /** Runs an operation that ends with its time limit or when the runner stops. */
    private <T, X extends Exception> T within(Duration limit, Operation<T, X> operation) throws X {
        CallContext ctx = CallContext.withTimeout(limit);
        try (ctx) {
            active.add(ctx);
            if (stopping) {
                ctx.cancel();
            }
            return operation.run(ctx);
        } finally {
            active.remove(ctx);
        }
    }

    /** False when the runner is stopping. */
    private boolean pause(Duration duration) {
        try {
            Thread.sleep(duration);
            return !stopping;
        } catch (InterruptedException e) {
            return false;
        }
    }
}
