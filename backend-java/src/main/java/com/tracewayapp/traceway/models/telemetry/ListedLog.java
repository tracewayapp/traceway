package com.tracewayapp.traceway.models.telemetry;

import com.tracewayapp.traceway.json.EncodedJson;
import java.time.Instant;
import java.util.UUID;

/**
 * A log of the list. Its attributes are JSON right away: the list only passes them on, and making objects of them
 * and writing those took longer than fetching the rows.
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
        EncodedJson resourceAttributes,
        String scopeSchemaUrl,
        String scopeName,
        String scopeVersion,
        EncodedJson scopeAttributes,
        EncodedJson logAttributes) {}
