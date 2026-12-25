package com.tracewayapp.traceway.models.telemetry.search;

import java.time.Duration;
import java.time.Instant;
import java.util.UUID;

/** The rows of one project in a time range; both ends are included. */
public record Window(UUID projectId, Instant from, Instant to) {
    /** How far from a known time the rows of one trace are looked for. */
    public static final Duration TRACE = Duration.ofHours(24);
    /** The same for a trace that crosses services. */
    public static final Duration DISTRIBUTED_TRACE = Duration.ofHours(48);

    public double minutes() {
        long nanos = Duration.between(from, to).toNanos();
        return Math.max(1, nanos / 60_000_000_000L + nanos % 60_000_000_000L / 60e9);
    }
}
