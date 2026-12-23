package com.tracewayapp.traceway.mcp.tools;

import com.tracewayapp.traceway.json.OmitEmpty;
import com.tracewayapp.traceway.mcp.json.GoInt;

import java.time.OffsetDateTime;
import java.util.Map;
import java.util.UUID;

/** One span. Its ids are lowercase hex: 32 characters for a trace, 16 for an OpenTelemetry span. */
record Span(
        UUID projectId,
        String traceId,
        String spanId,
        @OmitEmpty String parentSpanId,
        String name,
        OffsetDateTime startTime,
        long duration,
        OffsetDateTime recordedAt,
        @OmitEmpty @GoInt(GoInt.Width.INT32) long spanKind,
        @OmitEmpty @GoInt(GoInt.Width.INT32) long statusCode,
        @OmitEmpty String serviceName,
        @OmitEmpty String scopeName,
        @OmitEmpty Map<String, String> attributes,
        @OmitEmpty boolean attributesOmitted,
        @OmitEmpty String dbStatement) {}
