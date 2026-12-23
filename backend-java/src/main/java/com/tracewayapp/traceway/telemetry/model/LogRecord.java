package com.tracewayapp.traceway.telemetry.model;

import java.time.Instant;
import java.util.Map;
import java.util.UUID;

/** A row of log_records. */
public record LogRecord(
        UUID id,
        UUID projectId,
        Instant timestamp,
        String traceId,
        String spanId,
        int traceFlags,
        String severityText,
        int severityNumber,
        String serviceName,
        String body,
        String resourceSchemaUrl,
        Map<String, String> resourceAttributes,
        String scopeSchemaUrl,
        String scopeName,
        String scopeVersion,
        Map<String, String> scopeAttributes,
        Map<String, String> logAttributes) {}
