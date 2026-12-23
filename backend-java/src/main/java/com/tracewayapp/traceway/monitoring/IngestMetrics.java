package com.tracewayapp.traceway.monitoring;

import java.time.Instant;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;

/** What ingest reports about itself (Go's {@code app/monitoring/metrics.go} and {@code ingest_volume.go}). */
public final class IngestMetrics {
    public static final String TRACES = "traces";
    public static final String METRICS = "metrics";
    public static final String LOGS = "logs";
    public static final String PROFILES = "profiles";
    public static final String NATIVE = "native";

    private static final AtomicLong IN_FLIGHT = new AtomicLong();
    private static final LogVolume LOG_VOLUME = new LogVolume();

    private IngestMetrics() {}

    /** Call {@link #finished} in a finally block. */
    public static void started() {
        IN_FLIGHT.incrementAndGet();
    }

    public static void finished() {
        IN_FLIGHT.decrementAndGet();
    }

    public static long inFlight() {
        return IN_FLIGHT.get();
    }

    /**
     * One request's batch: the per-interval metrics, and the request's own timings on its span by table (the metrics
     * route writes two), so a slow export shows whether storage was slow.
     */
    public static void batch(String signal, String table, double convertMs, double storeMs, int rows, long bytes) {
        if (!Monitoring.enabled()) {
            return;
        }
        Monitoring.setAttribute("ingest." + table + ".convert_ms", oneDecimal(convertMs));
        Monitoring.setAttribute("ingest." + table + ".store_ms", oneDecimal(storeMs));
        Monitoring.setAttribute("ingest." + table + ".rows", rows);
        Map<String, String> tags = Map.of("signal", signal, "table", table);
        Monitoring.count("traceway.ingest.batches", 1, tags);
        Monitoring.count("traceway.ingest.rows", rows, tags);
        Monitoring.metricMax("traceway.ingest.batch.convert_ms", convertMs, tags);
        Monitoring.metricMax("traceway.ingest.batch.insert_ms", storeMs, tags);
        Monitoring.metricMax("traceway.ingest.batch.size", rows, tags);
        Monitoring.metricMax("traceway.ingest.batch.bytes", bytes, tags);
    }

    static String oneDecimal(double value) {
        return String.format(Locale.ROOT, "%.1f", value);
    }

    public static void healthchecksDropped(String signal, int count) {
        Monitoring.count("traceway.ingest.healthchecks_dropped", count, Map.of("signal", signal));
    }

    public static void rateLimited(int organizationId) {
        Monitoring.count("traceway.ingest.rate_limited", 1, Map.of("org_id", Integer.toString(organizationId)));
    }

    public static void logsReceived(int n) {
        LOG_VOLUME.add(second(), new LogVolume.Counts(n, 0, 0, 0, 0));
        Monitoring.count("traceway.ingest.logs.received", n, Map.of());
    }

    public static void logsAccepted(int n) {
        LOG_VOLUME.add(second(), new LogVolume.Counts(0, n, 0, 0, 0));
        Monitoring.count("traceway.ingest.logs.accepted", n, Map.of());
    }

    /** @param saturated the limiter had no room left for another key */
    public static void logsDropped(int n, boolean saturated) {
        LOG_VOLUME.add(second(), new LogVolume.Counts(0, 0, n, saturated ? 1 : 0, 0));
        Monitoring.count("traceway.ingest.logs.dropped", n, Map.of());
    }

    /** The outcome of one ingest request; {@link SelfMonitoring} records it for every ingest route. */
    static void outcome(String route, int status, long elapsedNanos) {
        if (status >= 400) {
            LOG_VOLUME.add(second(), new LogVolume.Counts(0, 0, 0, 0, 1));
        }
        Map<String, String> tags = Map.of("route", route, "status_class", status / 100 + "xx");
        Monitoring.count("traceway.ingest.requests", 1, tags);
        Monitoring.metricMax("traceway.ingest.request.duration_ms", elapsedNanos / 1000 / 1000.0, tags);
    }

    public static void reportVolume() {
        LogVolume.Counts v = LOG_VOLUME.lastHalfMinute(second());
        Monitoring.metric("traceway.ingest.logs.received_30s", v.received());
        Monitoring.metric("traceway.ingest.logs.accepted_30s", v.accepted());
        Monitoring.metric("traceway.ingest.logs.dropped_30s", v.dropped());
        Monitoring.metric("traceway.ingest.logs.limiter_saturated_30s", v.saturated());
        Monitoring.metric("traceway.ingest.failures_30s", v.failures());
    }

    /** The session recording uploader's state, every 10 s. */
    public static void recordingUploader(int queueDepth, int inFlight, long uploaded, long dropped, long failed) {
        Monitoring.metric("traceway.recordings.queue_depth", queueDepth);
        Monitoring.metric("traceway.recordings.in_flight", inFlight);
        Monitoring.metric("traceway.recordings.uploaded.delta", uploaded);
        Monitoring.metric("traceway.recordings.dropped.delta", dropped);
        Monitoring.metric("traceway.recordings.failed.delta", failed);
    }

    private static long second() {
        return Instant.now().getEpochSecond();
    }
}
