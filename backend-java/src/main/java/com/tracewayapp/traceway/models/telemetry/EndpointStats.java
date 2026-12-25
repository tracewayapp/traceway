package com.tracewayapp.traceway.models.telemetry;

import java.time.Instant;

/**
 * One endpoint over a range. A streaming one keeps its latency at 0: how long a connection lived is not latency.
 *
 * @param p50Duration in nanoseconds, as the other durations
 * @param impact how badly the endpoint hurts, 0 to 1 ({@link Impact})
 */
public record EndpointStats(String endpoint, long count, long p50Duration, long p95Duration, long p99Duration, long avgDuration,
        Instant lastSeen, double impact, String impactReason, boolean isStream, boolean hasRoot, boolean hasNonRoot) {}
