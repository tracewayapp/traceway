package com.tracewayapp.traceway.services.notifications;

import java.time.Duration;

/** The lengths a rule's config gives in minutes. */
final class Minutes {
    private Minutes() {}

    /** Wraps around past 292 years instead of failing, because a stored config may hold any number. */
    static Duration of(long n) {
        return Duration.ofNanos(n * 60_000_000_000L);
    }
}
