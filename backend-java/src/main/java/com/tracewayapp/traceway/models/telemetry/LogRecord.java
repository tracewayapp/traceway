package com.tracewayapp.traceway.models.telemetry;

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
        Map<String, String> logAttributes) {
    public LogRecord withAttributes(Map<String, String> resource, Map<String, String> scope, Map<String, String> log) {
        return new LogRecord(id, projectId, timestamp, traceId, spanId, traceFlags, severityText, severityNumber, serviceName,
                body, resourceSchemaUrl, resource, scopeSchemaUrl, scopeName, scopeVersion, scope, log);
    }
}
