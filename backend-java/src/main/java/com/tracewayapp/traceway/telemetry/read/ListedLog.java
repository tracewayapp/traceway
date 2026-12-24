package com.tracewayapp.traceway.telemetry.read;

import com.tracewayapp.traceway.json.RawJson;
import com.tracewayapp.traceway.telemetry.model.LogRecord;
import java.time.Instant;
import java.util.Map;
import java.util.UUID;

/**
 * A log of the list. Its attributes stay the JSON they are stored as: the list only passes them on, and reading and
 * writing them again took longer than fetching the rows.
 */
public record ListedLog(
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
        RawJson resourceAttributes,
        String scopeSchemaUrl,
        String scopeName,
        String scopeVersion,
        RawJson scopeAttributes,
        RawJson logAttributes) {
    static ListedLog of(LogRecord log) {
        return new ListedLog(log.id(), log.projectId(), log.timestamp(), log.traceId(), log.spanId(), log.traceFlags(),
                log.severityText(), log.severityNumber(), log.serviceName(), log.body(), log.resourceSchemaUrl(),
                json(log.resourceAttributes()), log.scopeSchemaUrl(), log.scopeName(), log.scopeVersion(),
                json(log.scopeAttributes()), json(log.logAttributes()));
    }

    private static RawJson json(Map<String, String> attributes) {
        return attributes == null ? null : RawJson.of(attributes);
    }
}
