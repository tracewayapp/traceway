package com.tracewayapp.traceway.monitors.engine;

import com.tracewayapp.traceway.config.Config;
import com.tracewayapp.traceway.monitors.model.SyntheticCheck;

import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.Locale;

/** The {@code SYNTHETICS_*} variables, checked and defaulted. */
public record SyntheticsSettings(boolean cloud, Duration poll, BrowserMode browserMode, boolean allowPrivateTargets,
                                 int httpConcurrency, int browserConcurrency, Path playwright, String sandbox,
                                 String runnerSecret) {
    public static final int MIN_INTERVAL_SECONDS = 30;
    public static final int MAX_INTERVAL_SECONDS = 86400;
    public static final int MAX_TIMEOUT_SECONDS = 120;
    private static final int DEFAULT_TIMEOUT_SECONDS = 30;
    private static final Duration MAX_RUN_EXPIRY = Duration.ofMinutes(5);
    private static final String DEFAULT_PLAYWRIGHT = "/opt/traceway-playwright";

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

    public static SyntheticsSettings of(Config cfg) {
        return new SyntheticsSettings(cfg.cloudMode(), Config.pollSeconds(cfg.syntheticsPollSeconds, 15),
                BrowserMode.of(cfg.syntheticsBrowserMode),
                // The cloud must never let a monitor reach the platform's own network. Anywhere else, watching services
                // on the local network is what people install Traceway for.
                !cfg.cloudMode() && !cfg.syntheticsAllowPrivateTargets.equals("false"),
                positive(cfg.syntheticsHTTPConcurrency, 8), positive(cfg.syntheticsBrowserConcurrency, 2),
                Path.of(cfg.syntheticsPlaywrightDir.isEmpty() ? DEFAULT_PLAYWRIGHT : cfg.syntheticsPlaywrightDir),
                cfg.syntheticsBrowserSandbox, cfg.syntheticsRunnerSecret);
    }

    private static int positive(String value, int fallback) {
        try {
            int parsed = Integer.parseInt(value);
            return parsed < 1 ? fallback : parsed;
        } catch (NumberFormatException e) {
            return fallback;
        }
    }

    /** When a queued run is no longer worth executing: after its interval, or five minutes for rare checks. */
    public static Instant runExpiry(Instant scheduledFor, int intervalSeconds) {
        Duration interval = Duration.ofSeconds(intervalSeconds);
        return scheduledFor.plus(interval.compareTo(MAX_RUN_EXPIRY) > 0 ? MAX_RUN_EXPIRY : interval);
    }

    static Duration timeout(SyntheticCheck check) {
        int seconds = check.timeoutSeconds() < 1 ? DEFAULT_TIMEOUT_SECONDS : check.timeoutSeconds();
        return Duration.ofSeconds(Math.min(seconds, MAX_TIMEOUT_SECONDS));
    }
}
