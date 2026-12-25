package com.tracewayapp.traceway.config;

import java.nio.file.Path;
import java.time.Duration;
import java.util.Locale;

/**
 * How monitors are run.
 *
 * @param cloudMode      whether people who share the server with others write the scripts
 * @param privateTargets whether a monitor may reach addresses of the server's own network
 * @param sandbox        what a browser monitor's script runs in
 * @param runnerSecret   what remote runners identify themselves with
 */
public record SyntheticsSettings(boolean cloudMode, Duration poll, BrowserMode browserMode, boolean privateTargets,
        int httpConcurrency, int browserConcurrency, Path playwright, String sandbox, String runnerSecret) {
    /** Who executes browser monitors: nobody, this process, or a fleet of remote runners. */
    public enum BrowserMode {
        OFF, EMBEDDED, REMOTE;

        static BrowserMode of(String value) {
            return switch (value) {
                case "embedded" -> EMBEDDED;
                case "remote" -> REMOTE;
                default -> OFF;
            };
        }

        @Override
        public String toString() {
            return name().toLowerCase(Locale.ROOT);
        }
    }

    static SyntheticsSettings of(Variables env) {
        boolean cloudMode = env.isTrue("CLOUD_MODE");
        return new SyntheticsSettings(
                cloudMode,
                env.poll("SYNTHETICS_POLL_SECONDS", 15),
                BrowserMode.of(env.text("SYNTHETICS_BROWSER_MODE")),
                // The cloud must never let a monitor reach the platform's own network. Anywhere else, watching services on the
                // local network is what people install Traceway for.
                !cloudMode && !env.text("SYNTHETICS_ALLOW_PRIVATE_TARGETS").equals("false"),
                env.number("SYNTHETICS_HTTP_CONCURRENCY", 1, 8),
                env.number("SYNTHETICS_BROWSER_CONCURRENCY", 1, 2),
                Path.of(env.text("SYNTHETICS_PLAYWRIGHT_DIR", "/opt/traceway-playwright")),
                env.text("SYNTHETICS_BROWSER_SANDBOX"),
                env.text("SYNTHETICS_RUNNER_SECRET"));
    }
}
