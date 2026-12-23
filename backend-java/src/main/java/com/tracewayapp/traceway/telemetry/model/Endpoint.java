package com.tracewayapp.traceway.telemetry.model;

import com.tracewayapp.traceway.json.OmitEmpty;

import java.time.Instant;
import java.util.Map;
import java.util.UUID;

/** A row of endpoints_v2. {@code duration} is in nanoseconds; ids are lowercase hex. */
public record Endpoint(
        UUID id,
        UUID projectId,
        String endpoint,
        long duration,
        Instant recordedAt,
        int statusCode,
        int bodySize,
        String clientIP,
        Map<String, String> attributes,
        String appVersion,
        String serverName,
        String traceId,
        String spanId,
        @OmitEmpty String parentSpanId,
        boolean isStream,
        boolean isRoot) {}
