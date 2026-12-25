package com.tracewayapp.traceway.services.synthetics.browser;

import com.tracewayapp.traceway.net.CallContext;
import com.tracewayapp.traceway.util.Quoting;
import java.io.Closeable;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;
import tools.jackson.core.JacksonException;

/**
 * Runs {@code @playwright/test} scripts with Node from a prepared directory that holds {@code node_modules} with a
 * pinned Playwright (the {@code :browser} image, or the operator's own). Used by the server in embedded mode and by the
 * remote runner. npm and npx are never used: the Playwright CLI is started directly.
 */
public final class Playwright {
    private static final int MAX_OUTPUT_BYTES = 16 << 10;

    private final Path harness;
    private final Sandbox sandbox;

    public Playwright(Path harness, Sandbox sandbox) {
        this.harness = harness.toAbsolutePath().normalize();
        this.sandbox = sandbox;
    }

    /**
     * The outcome of a test run.
     *
     * @param durationMs what Playwright measured, 0 when it wrote no report
     * @param error      empty when the test passed
     * @param screenshot the first failure screenshot, or null
     * @param output     the end of what the run printed
     */
    public record Result(boolean passed, double durationMs, String error, byte[] screenshot, String output) {}

    /** Throws when node or the Playwright CLI is missing. */
    public static void validate(Path harness) throws BrowserException {
        node();
        Path cli = cli(harness);
        if (!Files.exists(cli)) {
            throw new BrowserException("playwright CLI not found at " + cli
                    + " (install @playwright/test in the harness directory): stat " + cli + ": no such file or directory");
        }
    }

    static Path node() throws BrowserException {
        try {
            return Commands.find("node");
        } catch (BrowserException e) {
            throw new BrowserException("node is not on PATH: " + e.getMessage(), e);
        }
    }

    private static Path cli(Path harness) {
        return harness.resolve("node_modules/@playwright/test/cli.js");
    }

    /** Where the browsers are installed. Needed because the script runs with a HOME of its own. */
    static Path browsers() {
        String configured = System.getenv("PLAYWRIGHT_BROWSERS_PATH");
        if (configured != null && !configured.isEmpty()) {
            return Path.of(configured);
        }
        String home = System.getenv("HOME");
        if (home == null || home.isEmpty()) {
            return null;
        }
        boolean mac = System.getProperty("os.name").startsWith("Mac");
        return Path.of(home, mac ? "Library/Caches/ms-playwright" : ".cache/ms-playwright");
    }

    /**
     * Runs one script. When the context ends, the run and every process it started are killed.
     *
     * @param env     the check's own variables. The server's environment is not passed on: a script must never see the
     *                JWT secret or the database passwords.
     * @param timeout the time the context allows; a test gets slightly less, so that a hanging assertion is reported by
     *                Playwright instead of being killed
     */
    public Result run(CallContext ctx, String script, Map<String, String> env, Duration timeout) throws BrowserException {
        Path runs = harness.resolve(".runs");
        Path run = null;
        String step = "failed to create runs dir: ";
        try {
            Files.createDirectories(runs);
            step = "failed to create run dir: ";
            run = Files.createTempDirectory(runs, "run-");
            step = "failed to create run subdir: ";
            for (String name : List.of("spec", "output", "home")) {
                Files.createDirectory(run.resolve(name));
            }
            step = "failed to write spec: ";
            Files.writeString(run.resolve("spec/check.spec.ts"), script);
            step = "failed to write config: ";
            Files.writeString(run.resolve("traceway.config.cjs"), config(run, timeout));
            return execute(ctx, run, env);
        } catch (IOException e) {
            throw new BrowserException(step + e, e);
        } finally {
            deleteTree(run);
        }
    }

    private static String config(Path run, Duration timeout) {
        Duration test = timeout.minusSeconds(5);
        if (test.compareTo(Duration.ofSeconds(5)) < 0) {
            test = timeout.multipliedBy(8).dividedBy(10);
        }
        return """
                module.exports = {
                	testDir: %s,
                	outputDir: %s,
                	timeout: %d,
                	retries: 0,
                	workers: 1,
                	reporter: [['json']],
                	use: {
                		headless: true,
                		screenshot: 'only-on-failure',
                		launchOptions: { args: ['--no-sandbox', '--disable-dev-shm-usage'] },
                	},
                };
                """.formatted(Quoting.quote(run.resolve("spec").toString()), Quoting.quote(run.resolve("output").toString()),
                test.toMillis());
    }

    private List<String> command(Path node, Path run) throws BrowserException {
        List<String> test = List.of(node.toString(), cli(harness).toString(), "test", "--config",
                run.resolve("traceway.config.cjs").toString());
        if (sandbox == Sandbox.OFF) {
            return test;
        }
        List<String> command = new ArrayList<>();
        command.add(Sandbox.bwrap().toString());
        command.addAll(Sandbox.arguments(new Sandbox.Paths(node, harness, run, browsers())));
        command.addAll(test);
        return command;
    }

    private Result execute(CallContext ctx, Path run, Map<String, String> env) throws BrowserException {
        Path report = run.resolve("report.json");
        ProcessBuilder builder = new ProcessBuilder(Commands.leadingGroup(command(node(), run)))
                .directory(harness.toFile()).redirectErrorStream(true);
        Commands.Finished finished;
        try {
            setEnvironment(builder.environment(), run, report, env);
            Process process = builder.start();
            process.getOutputStream().close();
            Closeable kill = ctx.closeOnEnd(() -> Commands.killGroup(process));
            finished = Commands.collect(process, MAX_OUTPUT_BYTES);
            ctx.release(kill);
        } catch (IOException | IllegalArgumentException e) {
            finished = new Commands.Finished("", false);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new BrowserException("interrupted", e);
        }

        byte[] json;
        try {
            json = Files.readAllBytes(report);
        } catch (IOException e) {
            String error = "playwright did not produce a report";
            if (ctx.failure() != null) {
                error = "the test run exceeded its timeout and was killed";
            } else if (!finished.ok()) {
                error += ": " + Commands.firstLines(finished.output(), 5);
            }
            return new Result(false, 0, error, null, finished.output());
        }
        try {
            PlaywrightReport.Summary summary = PlaywrightReport.read(json);
            return new Result(summary.passed(), summary.durationMs(), summary.error(), screenshot(summary.screenshot()),
                    finished.output());
        } catch (JacksonException e) {
            return new Result(false, 0, "failed to parse the playwright report: " + e.getMessage(), null, finished.output());
        }
    }

    private static void setEnvironment(Map<String, String> target, Path run, Path report, Map<String, String> env) {
        String path = System.getenv("PATH");
        target.clear();
        target.put("PATH", path == null ? "" : path);
        target.put("HOME", run.resolve("home").toString());
        target.put("TMPDIR", run.toString());
        target.put("PLAYWRIGHT_JSON_OUTPUT_NAME", report.toString());
        if (browsers() != null) {
            target.put("PLAYWRIGHT_BROWSERS_PATH", browsers().toString());
        }
        if (env != null) {
            env.forEach((name, value) -> {
                String trimmed = name.strip();
                if (!trimmed.isEmpty() && trimmed.indexOf('=') < 0 && trimmed.indexOf('\0') < 0) {
                    target.put(trimmed, value == null ? "" : value);
                }
            });
        }
    }

    private static byte[] screenshot(String path) {
        if (path.isEmpty()) {
            return null;
        }
        try {
            return Files.readAllBytes(Path.of(path));
        } catch (IOException e) {
            return null;
        }
    }

    static void deleteTree(Path root) {
        if (root == null) {
            return;
        }
        try (Stream<Path> files = Files.walk(root)) {
            for (Path file : files.sorted(Comparator.reverseOrder()).toList()) {
                Files.deleteIfExists(file);
            }
        } catch (IOException e) {
            // Best effort: a leftover run directory does no harm.
        }
    }
}
