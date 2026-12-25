package com.tracewayapp.traceway.models.synthetics;

import java.time.Instant;
import java.util.UUID;

/** One row of {@code check_results} as it is written. {@code tlsDaysRemaining} is -1 without a certificate. */
public record CheckResult(UUID projectId, int checkId, int runId, String checkType, Instant recordedAt, Instant executedAt,
                          String status, double latencyMs, int statusCode, String errorMessage, String executedBy,
                          String screenshotKey, String outputKey, int tlsDaysRemaining) {
    /** A result as the API returns it. */
    public record Entry(int runId, String checkType, Instant recordedAt, Instant executedAt, String status, double latencyMs,
                        int statusCode, String errorMessage, String executedBy, String screenshotKey, String outputKey,
                        int tlsDaysRemaining) {}

    /** The results of a check over a range; the latency leaves missed runs out. */
    public record Aggregates(long total, long up, long down, long missed, double avgLatencyMs) {}

    /** One time bucket of a check's results. */
    public record SeriesPoint(Instant bucket, long total, long up, long missed, double avgLatencyMs, double maxLatencyMs) {}
}
