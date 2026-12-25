package com.tracewayapp.traceway.models.telemetry;

import com.tracewayapp.traceway.json.OmitEmpty;
import java.time.Instant;
import java.util.Map;
import java.util.UUID;

/**
 * One stored span under the ids it arrived with: 32 hex characters for a trace, 16 for an OpenTelemetry span, 32 for one
 * of the native protocol.
 *
 * @param attributesOmitted the attributes were too large to send with the graph
 * @param dbStatement       the start of the database statement, sent when a read leaves the attributes out
 * @param httpStatus        the HTTP response status, sent when a read leaves the attributes out
 */
public record Span(
        UUID projectId,
        String traceId,
        String spanId,
        @OmitEmpty String parentSpanId,
        String name,
        Instant startTime,
        long duration,
        Instant recordedAt,
        @OmitEmpty int spanKind,
        @OmitEmpty int statusCode,
        @OmitEmpty String serviceName,
        @OmitEmpty String scopeName,
        @OmitEmpty Map<String, String> attributes,
        @OmitEmpty boolean attributesOmitted,
        @OmitEmpty String dbStatement,
        @OmitEmpty String httpStatus) {

    public Span withAttributes(Map<String, String> loaded, boolean omitted) {
        return new Span(projectId, traceId, spanId, parentSpanId, name, startTime, duration, recordedAt, spanKind, statusCode,
                serviceName, scopeName, loaded, omitted, dbStatement, httpStatus);
    }
}
