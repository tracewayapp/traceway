package com.tracewayapp.traceway.mcp.tools;

import com.tracewayapp.traceway.json.OmitEmpty;

import java.time.OffsetDateTime;
import java.util.Map;
import java.util.UUID;

/** One run of a background task. */
record Task(
        UUID id,
        UUID projectId,
        String taskName,
        long duration,
        OffsetDateTime recordedAt,
        String clientIP,
        Map<String, String> attributes,
        String appVersion,
        String serverName,
        String traceId,
        String spanId,
        @OmitEmpty String parentSpanId,
        boolean isRoot) {}
