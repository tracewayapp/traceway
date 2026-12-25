package com.tracewayapp.traceway.runner;

import java.net.InetAddress;
import java.net.UnknownHostException;
import java.nio.file.Path;
import java.util.Map;

/** The environment of the remote runner. */
record RunnerConfig(String baseUrl, String secret, String name, String monitoring, int workers, String harness, String sandbox) {
    private static final int DEFAULT_WORKERS = 2;
    private static final int MAX_WORKERS = 16;

    /** Throws with the text to show when a required variable is missing. */
    static RunnerConfig from(Map<String, String> env) {
        String url = env.getOrDefault("TRACEWAY_URL", "").replaceAll("/+$", "");
        String secret = env.getOrDefault("TRACEWAY_RUNNER_SECRET", "");
        if (url.isEmpty() || secret.isEmpty()) {
            throw new IllegalArgumentException(
                    "TRACEWAY_URL and TRACEWAY_RUNNER_SECRET are required "
                            + "(the secret must match the server's SYNTHETICS_RUNNER_SECRET)");
        }
        String name = env.getOrDefault("TRACEWAY_RUNNER_NAME", "").strip();
        String harness = env.getOrDefault("SYNTHETICS_PLAYWRIGHT_DIR", "");
        return new RunnerConfig(url, secret, name.isEmpty() ? hostname() : name,
                env.getOrDefault("TRACEWAY_RUNNER_MONITORING", "").strip(), workers(env.getOrDefault("RUNNER_WORKERS", "")),
                harness.isEmpty() ? "." : harness, env.getOrDefault("SYNTHETICS_BROWSER_SANDBOX", ""));
    }

    Path harnessPath() {
        return Path.of(harness);
    }

    private static String hostname() {
        try {
            return InetAddress.getLocalHost().getHostName();
        } catch (UnknownHostException e) {
            return "unnamed";
        }
    }

    private static int workers(String value) {
        try {
            int workers = Integer.parseInt(value);
            return workers < 1 || workers > MAX_WORKERS ? DEFAULT_WORKERS : workers;
        } catch (NumberFormatException e) {
            return DEFAULT_WORKERS;
        }
    }
}
