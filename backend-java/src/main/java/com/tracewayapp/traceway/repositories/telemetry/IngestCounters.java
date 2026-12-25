package com.tracewayapp.traceway.repositories.telemetry;

import com.tracewayapp.traceway.config.Log;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.LongAdder;

/** What ingest lost since the process started, read by {@code /api/health/deep}. */
public final class IngestCounters {
    private static final long REPORT_INTERVAL_NANOS = 60_000_000_000L;

    private static final Map<String, LongAdder> DROPPED_ROWS = new ConcurrentHashMap<>();
    private static final LongAdder INSERT_FAILURES = new LongAdder();
    private static final LongAdder INGEST_REJECTED = new LongAdder();
    private static final LongAdder SPAN_TIME_FALLBACKS = new LongAdder();
    private static final AtomicLong PENDING_REJECTED_SPANS = new AtomicLong();
    private static final AtomicLong LAST_SPAN_REPORT = new AtomicLong(System.nanoTime() - REPORT_INTERVAL_NANOS);

    private IngestCounters() {}

    public static void rowDropped(String table) {
        DROPPED_ROWS.computeIfAbsent(table, key -> new LongAdder()).increment();
    }

    public static void insertFailed() {
        INSERT_FAILURES.increment();
    }

    /** A request the ingest admission gate turned away. */
    public static void ingestRejected() {
        INGEST_REJECTED.increment();
    }

    /** A span whose start cannot be stored and that is filed under its ingest time instead. */
    public static void spanTimeFallback() {
        SPAN_TIME_FALLBACKS.increment();
    }

    /** A span the store refuses; reported at most once a minute. */
    public static void spanRejected(Exception reason) {
        rowDropped("spans_v2");
        PENDING_REJECTED_SPANS.incrementAndGet();
        long now = System.nanoTime();
        long last = LAST_SPAN_REPORT.get();
        if (now - last >= REPORT_INTERVAL_NANOS && LAST_SPAN_REPORT.compareAndSet(last, now)) {
            Log.error("otel span insert: rejected " + PENDING_REJECTED_SPANS.getAndSet(0) + " spans since last report", reason);
        }
    }

    public static Map<String, Long> droppedRows() {
        Map<String, Long> rows = new TreeMap<>();
        DROPPED_ROWS.forEach((table, count) -> rows.put(table, count.sum()));
        return rows;
    }

    public static long insertFailures() {
        return INSERT_FAILURES.sum();
    }

    public static long ingestRejections() {
        return INGEST_REJECTED.sum();
    }

    public static long spanTimeFallbacks() {
        return SPAN_TIME_FALLBACKS.sum();
    }
}
