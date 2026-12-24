package com.tracewayapp.traceway.ops.retention;

import com.tracewayapp.traceway.config.Log;
import com.tracewayapp.traceway.db.Db;
import com.tracewayapp.traceway.db.Dialect;
import com.tracewayapp.traceway.telemetry.store.MetricHistogramRepository;
import jakarta.inject.Inject;
import jakarta.inject.Singleton;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.function.BooleanSupplier;

/** The upkeep of the embedded telemetry database, which has no expiry of its own. */
@Singleton
final class TelemetryRetention {
    private final Db db;
    private final MetricHistogramRepository metricHistogramRepository;

    @Inject
    TelemetryRetention(Db db, MetricHistogramRepository metricHistogramRepository) {
        this.db = db;
        this.metricHistogramRepository = metricHistogramRepository;
    }

    private record Target(String table, String column) {}

    private static final List<Target> TARGETS = List.of(
            new Target("endpoints_v2", "recorded_at"),
            new Target("tasks_v2", "recorded_at"),
            new Target("exceptions_v2", "recorded_at"),
            new Target("spans_v2", "recorded_at"),
            new Target("ai_traces_v2", "recorded_at"),
            // The tables V2 replaced hold history for the move-over.
            new Target("endpoints", "recorded_at"),
            new Target("tasks", "recorded_at"),
            new Target("exception_stack_traces", "recorded_at"),
            new Target("spans", "recorded_at"),
            new Target("metric_points", "recorded_at"),
            new Target("metric_histograms", "recorded_at"),
            new Target("metric_exemplars", "recorded_at"),
            new Target("session_recordings", "recorded_at"),
            new Target("fired_notifications", "fired_at"),
            new Target("check_results", "recorded_at"),
            new Target("ai_traces", "recorded_at"),
            new Target("log_records", "timestamp"),
            new Target("sessions", "started_at"),
            new Target("profiling_samples", "start_time"),
            new Target("profiles", "recorded_at"),
            new Target("profiling_stacks", "last_seen"));

    /** How long histogram rows stay at minute grain before they are folded into one row per cell per hour. */
    private static final Duration MINUTE_ROWS = Duration.ofHours(6);

    /** A table that cannot be pruned does not keep the others from it. */
    void prune(int days, BooleanSupplier stopping) {
        Instant cutoff = Instant.now().minus(Duration.ofDays(days));
        for (Target target : TARGETS) {
            if (stopping.getAsBoolean()) {
                return;
            }
            attempt("retention: delete from telemetry." + target.table() + " failed", () -> db.telemetry().withHandle(handle ->
                    handle.createUpdate("DELETE FROM " + target.table() + " WHERE " + target.column() + " < :cutoff")
                            .bind("cutoff", cutoff).execute()));
        }
        attempt("retention: recording reasons", () -> db.telemetry().withHandle(handle ->
                handle.createUpdate("DELETE FROM session_recording_reasons WHERE fired_at < :cutoff")
                        .bind("cutoff", cutoff.toEpochMilli()).execute()));
        compactHistograms();
        reclaimDisk(stopping);
    }

    void compactHistograms() {
        attempt("retention: metric_histograms compaction failed",
                () -> metricHistogramRepository.compact(Instant.now().minus(MINUTE_ROWS)));
    }

    /** Deleting only frees pages inside the file; this hands them back to the file system. */
    void reclaimDisk(BooleanSupplier stopping) {
        boolean duckDb = db.telemetry().dialect() == Dialect.DUCKDB;
        List<String> statements = duckDb ? List.of("CHECKPOINT")
                : List.of("PRAGMA incremental_vacuum", "PRAGMA optimize", "PRAGMA wal_checkpoint(TRUNCATE)");
        for (String statement : statements) {
            if (stopping.getAsBoolean()) {
                return;
            }
            attempt("retention: telemetry maintenance \"" + statement + "\" failed", () -> db.telemetry().useHandle(handle -> {
                try (var plain = handle.getConnection().createStatement()) {
                    if (duckDb) {
                        plain.execute(statement);
                    } else {
                        // An incremental vacuum frees one page per step, and only an update is stepped to its end.
                        plain.executeUpdate(statement);
                    }
                }
            }));
        }
    }

    private interface Step {
        void run() throws Exception;
    }

    private static void attempt(String failure, Step step) {
        try {
            step.run();
        } catch (Exception e) {
            Log.errorOnSpan(failure, e);
        }
    }

    /** Deletes what is strictly older than the newest {@code maxRows}, so ties at the boundary stay; returns how many went. */
    int capLogRecords(int maxRows) {
        return db.telemetry().withHandle(handle -> handle.createUpdate("""
                        DELETE FROM log_records WHERE timestamp <
                        (SELECT timestamp FROM log_records ORDER BY timestamp DESC LIMIT 1 OFFSET :newest)""")
                .bind("newest", maxRows - 1).execute());
    }
}
