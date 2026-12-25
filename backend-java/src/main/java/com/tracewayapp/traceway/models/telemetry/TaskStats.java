package com.tracewayapp.traceway.models.telemetry;

import java.time.Instant;

/** One background task over a range; durations in nanoseconds. */
public record TaskStats(String taskName, long count, long p50Duration, long p95Duration, long avgDuration, Instant lastSeen,
        boolean hasRoot, boolean hasNonRoot) {}
