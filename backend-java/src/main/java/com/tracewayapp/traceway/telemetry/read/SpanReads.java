package com.tracewayapp.traceway.telemetry.read;

import com.tracewayapp.traceway.db.Repositories;
import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/**
 * The reads over spans_v2. A retried export stores a span again; every read here answers one version of it, the same one
 * everywhere. Reads of a trace that stay within limits are in {@link SpanGraphs}.
 */
public interface SpanReads extends ChartReads<SpanReads.Charted> {
    static SpanReads get() {
        return Repositories.get(SpanReads.class);
    }

    /** What a span chart measures: an attribute, or the duration in milliseconds when {@code attribute} is empty. */
    record Charted(SpanSearch search, String attribute) {}

    /** A request a browser session made, with the attributes its timeline row shows. */
    record SessionRequest(String traceId, String spanId, String name, Instant startTime, long duration, int statusCode,
                          String method, String url, String httpStatus, String errorType) {}

    /** The spans of the traces without attributes, ordered by start, at most {@link SpanGraphs#MAX_ROWS} + 1. */
    List<Span> topology(List<SpanLookup> lookups, long fromNanos);

    /**
     * One whole trace across the projects of the lookups with statement and status previews, the most important spans
     * first, at most {@link SpanGraphs#MAX_ROWS} + 1.
     */
    List<Span> outline(List<SpanLookup> lookups);

    /**
     * The attributes of some spans of a trace, by span id. The limits apply inside the database, so an oversized value is
     * never transferred.
     */
    Map<String, SpanAttributes> attributes(SpanLookup lookup, Collection<String> spanIds, long budget);

    /** Whether a failed read ran into a limit of the store rather than a fault. */
    default boolean isReadLimit(TelemetryReadException failure) {
        return false;
    }

    /** The stored {@code ResourceSpans} of a span, within a day of {@code at}. */
    Optional<byte[]> otlp(UUID projectId, String traceId, String spanId, Instant at);

    /** {@code orderBy} is start_time or duration, with asc or desc behind it. */
    Page<Span> search(SpanSearch search, String orderBy, Page.Request page);

    /** The services that reported spans, the busiest first. */
    List<String> services(Window window);

    List<SessionRequest> sessionRequests(Breadcrumbs query);
}
