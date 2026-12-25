package com.tracewayapp.traceway.models.telemetry;

/** The runs of one task added up: durations in milliseconds, throughput per minute. */
public record TaskSummary(long count, double avgDuration, double medianDuration, double p95Duration, double p99Duration,
        double throughput) {}
