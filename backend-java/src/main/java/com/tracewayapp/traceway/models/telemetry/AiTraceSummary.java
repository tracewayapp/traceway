package com.tracewayapp.traceway.models.telemetry;

/** The calls of one trace name added up: durations in milliseconds, throughput per minute. */
public record AiTraceSummary(long count, double avgDuration, double medianDuration, double p95Duration, long totalTokens,
        double totalCost, double avgInputTokens, double avgOutputTokens, double throughput) {}
