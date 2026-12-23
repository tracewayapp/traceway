package com.tracewayapp.traceway.telemetry.read;

import com.tracewayapp.traceway.telemetry.store.SpanOwner;
import com.tracewayapp.traceway.telemetry.store.SpanTimes;
import java.time.Instant;
import java.util.Collection;
import java.util.UUID;

/**
 * Which spans to read: a trace in a project and, for a subtree, the span it hangs under.
 *
 * @param recordedAt the time the read is held to a day either side of
 * @param startNanos the start of the span {@code spanId}, to read a trace again from there when the row cap cut it off;
 *                   0 when unknown
 */
public record SpanLookup(UUID projectId, String traceId, String spanId, Instant recordedAt, long startNanos) {
    /** The subtree under an endpoint, a task or an AI trace, each of which is recorded at its span's start. */
    public static SpanLookup under(UUID projectId, String traceId, String spanId, Instant recordedAt) {
        return new SpanLookup(projectId, traceId, spanId, recordedAt,
                recordedAt.getEpochSecond() > 0 ? SpanTimes.toNanos(recordedAt) : 0);
    }

    public static SpanLookup trace(UUID projectId, String traceId, Instant recordedAt) {
        return new SpanLookup(projectId, traceId, "", recordedAt, 0);
    }

    SpanOwner owner() {
        return new SpanOwner(projectId, traceId, spanId);
    }

    /** {@code AND recorded_at ...} over the windows of all the lookups. */
    static Sql window(Collection<SpanLookup> lookups) {
        Instant earliest = lookups.stream().map(SpanLookup::recordedAt).min(Instant::compareTo).orElseThrow();
        Instant latest = lookups.stream().map(SpanLookup::recordedAt).max(Instant::compareTo).orElseThrow();
        return Sql.of(" AND recorded_at >= ? AND recorded_at <= ?", earliest.minus(Window.TRACE), latest.plus(Window.TRACE));
    }
}
