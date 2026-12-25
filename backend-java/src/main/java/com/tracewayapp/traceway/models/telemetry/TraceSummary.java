package com.tracewayapp.traceway.models.telemetry;

import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.jspecify.annotations.Nullable;

/**
 * A trace of a list.
 *
 * @param name the name of the span the trace started with
 * @param projectId the project of that span
 * @param error the failure closest to the cause; null when nothing failed
 */
public record TraceSummary(String traceId, Instant startedAt, double durationMs, String name, UUID projectId, long spans,
        @Nullable Failure error, List<Part> parts) {
    public record Failure(UUID projectId, String serviceName, String message) {}

    /** The time one service spent in a trace, counted from the start of the trace. */
    public record Part(UUID projectId, String serviceName, double startMs, double endMs, long spans, long errors) {}
}
