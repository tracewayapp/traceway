package com.tracewayapp.traceway.models.telemetry;

/** The requests of one endpoint added up: durations in milliseconds, the error rate in percent, throughput per minute. */
public record EndpointSummary(long count, double avgDuration, double medianDuration, double p95Duration, double p99Duration,
        double apdex, double errorRate, double throughput, boolean isStream) {}
