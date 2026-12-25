package com.tracewayapp.traceway.services.synthetics;

import com.tracewayapp.traceway.models.synthetics.SyntheticCheck;
import java.time.Duration;
import java.time.Instant;

/** How long a run may wait and take. */
final class RunLimits {
    private static final int MAX_TIMEOUT_SECONDS = 120;
    private static final int DEFAULT_TIMEOUT_SECONDS = 30;
    private static final Duration MAX_EXPIRY = Duration.ofMinutes(5);

    private RunLimits() {}

    /** When a queued run is no longer worth executing: after its interval, or five minutes for rare checks. */
    static Instant expiry(Instant scheduledFor, int intervalSeconds) {
        Duration interval = Duration.ofSeconds(intervalSeconds);
        return scheduledFor.plus(interval.compareTo(MAX_EXPIRY) > 0 ? MAX_EXPIRY : interval);
    }

    static Duration timeout(SyntheticCheck check) {
        int seconds = check.timeoutSeconds() < 1 ? DEFAULT_TIMEOUT_SECONDS : check.timeoutSeconds();
        return Duration.ofSeconds(Math.min(seconds, MAX_TIMEOUT_SECONDS));
    }
}
