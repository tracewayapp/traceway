package com.tracewayapp.traceway.mcp.tools;

import com.tracewayapp.traceway.json.OmitEmpty;
import com.tracewayapp.traceway.mcp.json.GoInt;

import java.time.OffsetDateTime;
import java.util.Map;
import java.util.UUID;

/** One request. */
record Endpoint(
        UUID id,
        UUID projectId,
        String endpoint,
        long duration,
        OffsetDateTime recordedAt,
        @GoInt(GoInt.Width.INT16) long statusCode,
        @GoInt(GoInt.Width.INT32) long bodySize,
        String clientIP,
        Map<String, String> attributes,
        String appVersion,
        String serverName,
        String traceId,
        String spanId,
        @OmitEmpty String parentSpanId,
        boolean isStream,
        boolean isRoot) {}
