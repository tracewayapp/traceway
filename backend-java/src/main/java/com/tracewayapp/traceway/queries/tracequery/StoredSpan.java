package com.tracewayapp.traceway.queries.tracequery;

import java.util.Arrays;

/**
 * One stored version of a span. A retried export stores a span again.
 *
 * @param payload the OTLP {@code ResourceSpans} holding just this span
 * @param version orders versions of the same duration
 */
public record StoredSpan(String traceId, String spanId, String parentSpanId, long duration, byte[] payload, byte[] version) {
    /** Whether this is the version every read shows when both are stored: the longest one, then the greatest version. */
    boolean winsOver(StoredSpan other) {
        return duration != other.duration ? duration > other.duration : Arrays.compareUnsigned(version, other.version) > 0;
    }
}
