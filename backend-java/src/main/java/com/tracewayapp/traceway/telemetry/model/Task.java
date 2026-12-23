package com.tracewayapp.traceway.telemetry.model;

import com.tracewayapp.traceway.json.OmitEmpty;

import java.time.Instant;
import java.util.Map;
import java.util.UUID;

/** A row of tasks_v2. {@code duration} is in nanoseconds; ids are lowercase hex. */
public record Task(
        UUID id,
        UUID projectId,
        String taskName,
        long duration,
        Instant recordedAt,
        String clientIP,
        Map<String, String> attributes,
        String appVersion,
        String serverName,
        String traceId,
        String spanId,
        @OmitEmpty String parentSpanId,
        boolean isRoot) {}
