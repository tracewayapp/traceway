package com.tracewayapp.traceway.models.telemetry;

import java.time.Instant;

/** The LLM calls of one trace name over a range; durations in nanoseconds. */
public record AiTraceStats(String traceName, long count, long p50Duration, long p95Duration, long avgDuration, long totalTokens,
        double totalCost, double avgInputTokens, double avgOutputTokens, Instant lastSeen, boolean hasRoot, boolean hasNonRoot) {}
