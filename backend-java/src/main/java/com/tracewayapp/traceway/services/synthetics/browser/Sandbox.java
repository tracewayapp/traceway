package com.tracewayapp.traceway.services.synthetics.browser;

import com.tracewayapp.traceway.util.Quoting;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/** Whether check scripts run confined by bubblewrap ({@code SYNTHETICS_BROWSER_SANDBOX}). */
public enum Sandbox {
    BWRAP, OFF;

    private static final Duration PROBE_TIMEOUT = Duration.ofSeconds(15);
    private static final List<String> SYSTEM_DIRECTORIES = List.of("/usr", "/bin", "/sbin", "/lib", "/lib32", "/lib64");
    private static final List<String> SYSTEM_FILES = List.of("/etc/resolv.conf", "/etc/hosts", "/etc/nsswitch.conf",
            "/etc/localtime", "/etc/ssl", "/etc/pki", "/etc/ca-certificates", "/etc/ca-certificates.conf", "/etc/fonts",
            "/etc/passwd", "/etc/group", "/etc/machine-id");

    /** The paths a run needs to see. {@code browsers} is null when no browser directory is known. */
    record Paths(Path node, Path harness, Path run, Path browsers) {}

    @Override
    public String toString() {
        return name().toLowerCase(Locale.ROOT);
    }

    /** Tests bubblewrap where {@code bwrap} demands it or {@code auto} (also the empty setting) may use it. */
    public static Sandbox resolve(String configured, Path harness) throws BrowserException {
        switch (configured.trim().toLowerCase(Locale.ROOT)) {
            case "off" -> {
                return OFF;
            }
            case "bwrap" -> {
                probe(harness);
                return BWRAP;
            }
            case "", "auto" -> {
                try {
                    probe(harness);
                    return BWRAP;
                } catch (BrowserException e) {
                    return OFF;
                }
            }
            default -> throw new BrowserException(
                    "unknown sandbox " + Quoting.quote(configured) + ": expected auto, bwrap, or off");
        }
    }

    /** Runs {@code node --version} from a directory next to the real runs, so everything a run relies on is tried. */
    private static void probe(Path harness) throws BrowserException {
        String os = System.getProperty("os.name").toLowerCase(Locale.ROOT);
        if (!os.equals("linux")) {
            throw new BrowserException("bubblewrap is Linux-only (this host is " + os + ")");
        }
        List<String> command = new ArrayList<>();
        command.add(bwrap().toString());
        Path node = Playwright.node();
        Path runs = harness.resolve(".runs");
        try {
            Files.createDirectories(runs);
        } catch (IOException e) {
            throw new BrowserException("failed to create the runs dir in the harness: " + e, e);
        }
        Path directory;
        try {
            directory = Files.createTempDirectory(runs, ".probe-");
        } catch (IOException e) {
            throw new BrowserException("failed to create a probe dir in the harness: " + e, e);
        }
        try {
            command.addAll(arguments(new Paths(node, harness, directory, Playwright.browsers())));
            command.addAll(List.of(node.toString(), "--version"));
            Process process = new ProcessBuilder(command).redirectErrorStream(true).start();
            boolean ended = Commands.ended(process, PROBE_TIMEOUT);
            if (!ended) {
                Commands.killGroup(process);
            }
            Commands.Finished finished = Commands.collect(process, 16 << 10);
            if (!finished.ok()) {
                throw new BrowserException("the bubblewrap probe failed ("
                        + (ended ? "exit status " + process.exitValue() : "signal: killed") + "): "
                        + Commands.firstLines(finished.output(), 3));
            }
        } catch (IOException e) {
            throw new BrowserException("the bubblewrap probe failed (" + e.getMessage() + "): ", e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new BrowserException("the bubblewrap probe was interrupted", e);
        } finally {
            Playwright.deleteTree(directory);
        }
    }

    static Path bwrap() throws BrowserException {
        try {
            return Commands.find("bwrap");
        } catch (BrowserException e) {
            throw new BrowserException("bubblewrap (bwrap) is not on PATH: " + e.getMessage(), e);
        }
    }

    /** The bwrap arguments in front of the confined command. */
    static List<String> arguments(Paths paths) {
        List<String> args = new ArrayList<>(List.of("--die-with-parent", "--new-session", "--unshare-user", "--unshare-pid",
                "--unshare-ipc", "--unshare-uts", "--unshare-cgroup-try", "--proc", "/proc", "--dev", "/dev",
                "--tmpfs", "/tmp", "--tmpfs", "/dev/shm"));
        SYSTEM_DIRECTORIES.forEach(dir -> bind(args, "--ro-bind-try", dir));
        bind(args, "--ro-bind-try", "/sys");
        SYSTEM_FILES.forEach(file -> bind(args, "--ro-bind-try", file));
        Path nodeDirectory = paths.node().getParent();
        if (nodeDirectory != null && nodeDirectory.getNameCount() > 0) {
            bind(args, "--ro-bind-try", nodeDirectory.toString());
        }
        bind(args, "--ro-bind", paths.harness().toString());
        if (paths.browsers() != null) {
            bind(args, "--ro-bind-try", paths.browsers().toString());
        }
        // The harness bind also shows the directories of runs going on at the same time: hide them all, then bring back
        // only this one. node_modules lies above them, so module resolution still works.
        args.addAll(List.of("--tmpfs", paths.run().getParent().toString()));
        bind(args, "--bind", paths.run().toString());
        args.addAll(List.of("--chdir", paths.run().toString()));
        return args;
    }

    private static void bind(List<String> args, String option, String path) {
        args.addAll(List.of(option, path, path));
    }
}
