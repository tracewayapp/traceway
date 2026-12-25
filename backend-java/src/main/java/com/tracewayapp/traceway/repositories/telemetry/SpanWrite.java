package com.tracewayapp.traceway.repositories.telemetry;

import io.opentelemetry.proto.trace.v1.Span;
import java.time.Instant;
import java.util.Map;
import java.util.UUID;

/**
 * One span to store. {@code otlp} and {@code context} are what the sender exported; both are null for a span of the
 * native protocol, whose payload is built from the other fields. {@code attributes} is only read for native spans.
 */
public record SpanWrite(
        UUID projectId,
        String traceId,
        String spanId,
        String parentSpanId,
        String name,
        Instant startTime,
        long duration,
        int spanKind,
        int statusCode,
        String serviceName,
        String scopeName,
        Map<String, String> attributes,
        Span otlp,
        SpanContext context) {}
