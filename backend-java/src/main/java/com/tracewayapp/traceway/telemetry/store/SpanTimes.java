package com.tracewayapp.traceway.telemetry.store;

import java.time.Instant;

/** Span times as OTLP sends them: unsigned nanoseconds since the epoch ({@code shared/otel_time.go}). */
public final class SpanTimes {
    private static final long NANOS_PER_SECOND = 1_000_000_000L;
    /** ClickHouse partitions spans on a 32-bit DateTime. */
    private static final Instant PARTITION_MAX = Instant.parse("2106-02-07T06:28:15Z");

    private SpanTimes() {}

    public static Instant toInstant(long unsignedNanos) {
        return Instant.ofEpochSecond(Long.divideUnsigned(unsignedNanos, NANOS_PER_SECOND),
                Long.remainderUnsigned(unsignedNanos, NANOS_PER_SECOND));
    }

    /** Go's {@code Time.UnixNano}, which wraps for a time an int64 cannot hold. */
    public static long toNanos(Instant time) {
        return time.getEpochSecond() * NANOS_PER_SECOND + time.getNano();
    }

    /** Whether the start of a span can be used as the time its row is found by; the ingest time replaces it otherwise. */
    public static boolean isStorable(long startNanos) {
        return startNanos != 0 && !toInstant(startNanos).isAfter(PARTITION_MAX);
    }

    /** Zero for a missing or reversed interval; saturates instead of overflowing. */
    public static long duration(long startNanos, long endNanos) {
        if (Long.compareUnsigned(endNanos, startNanos) <= 0) {
            return 0;
        }
        long difference = endNanos - startNanos;
        return difference < 0 ? Long.MAX_VALUE : difference;
    }
}
