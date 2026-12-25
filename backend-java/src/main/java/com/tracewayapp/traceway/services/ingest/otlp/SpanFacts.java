package com.tracewayapp.traceway.services.ingest.otlp;

import com.tracewayapp.traceway.repositories.telemetry.SpanTimes;
import com.tracewayapp.traceway.util.Uuid5;
import io.opentelemetry.proto.trace.v1.Span;
import java.time.Instant;
import java.util.HexFormat;
import java.util.UUID;

/**
 * The identity and timing shared by a span and the row it is promoted to.
 *
 * @param id derived from the span's ids, so a retried export names the same request again
 */
record SpanFacts(
        Source source,
        UUID projectId,
        UUID id,
        String traceId,
        String spanId,
        String parentSpanId,
        Instant recordedAt,
        long duration) {
    static SpanFacts of(Source source, Span span, Instant ingestedAt) {
        HexFormat hex = HexFormat.of();
        long start = span.getStartTimeUnixNano();
        return new SpanFacts(source, source.project().id(),
                Uuid5.of(source.project().id(), span.getTraceId().concat(span.getSpanId()).toByteArray()),
                hex.formatHex(span.getTraceId().toByteArray()),
                hex.formatHex(span.getSpanId().toByteArray()),
                hex.formatHex(span.getParentSpanId().toByteArray()),
                SpanTimes.isStorable(start) ? SpanTimes.toInstant(start) : ingestedAt,
                SpanTimes.duration(start, span.getEndTimeUnixNano()));
    }

    boolean isRoot() {
        return parentSpanId.isEmpty();
    }
}
