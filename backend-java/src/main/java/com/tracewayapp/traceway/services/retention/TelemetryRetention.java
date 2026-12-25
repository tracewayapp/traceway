package com.tracewayapp.traceway.services.retention;

import com.tracewayapp.traceway.config.EmbeddedStorage;
import com.tracewayapp.traceway.config.Log;
import com.tracewayapp.traceway.db.Db;
import com.tracewayapp.traceway.db.Dialect;
import com.tracewayapp.traceway.monitoring.Monitoring;
import com.tracewayapp.traceway.repositories.telemetry.MetricHistogramRepository;
import com.tracewayapp.traceway.repositories.telemetry.embedded.SqliteFile;
import java.sql.Connection;
import java.sql.Statement;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.function.BooleanSupplier;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;

/** The upkeep of the embedded telemetry database, which has no expiry of its own. */
@Service
@EmbeddedStorage
class TelemetryRetention {
    private final JdbcClient jdbc;
    private final Db db;
    private final MetricHistogramRepository metricHistogramRepository;
    private final SqliteFile sqliteFile;

    TelemetryRetention(@Qualifier("telemetry") JdbcClient jdbc, Db db, MetricHistogramRepository metricHistogramRepository,
            SqliteFile sqliteFile) {
        this.jdbc = jdbc;
        this.db = db;
        this.metricHistogramRepository = metricHistogramRepository;
        this.sqliteFile = sqliteFile;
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

    static final int PAGES_PER_WRITE = 1000;
    /** SQLite lets a writer that found the file taken sleep up to 100 ms between tries, so a shorter pause could keep it out. */
    private static final Duration VACUUM_PAUSE = Duration.ofMillis(150);

    /** A table that cannot be pruned does not keep the others from it. */
    void prune(int days, BooleanSupplier stopping) {
        Instant cutoff = Instant.now().minus(Duration.ofDays(days));
        for (Target target : TARGETS) {
            if (stopping.getAsBoolean()) {
                return;
            }
            attempt("retention: delete from telemetry." + target.table() + " failed", () -> jdbc.sql("DELETE FROM " + target.table() + " WHERE " + target.column() + " < :cutoff")
                            .param("cutoff", cutoff).update());
        }
        attempt("retention: recording reasons", () -> jdbc.sql("DELETE FROM session_recording_reasons WHERE fired_at < :cutoff")
                        .param("cutoff", cutoff.toEpochMilli()).update());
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
        if (!duckDb) {
            attempt("retention: telemetry incremental_vacuum failed", () -> freePages(stopping));
        }
        List<String> statements = duckDb ? List.of("CHECKPOINT") : List.of("PRAGMA optimize", "PRAGMA wal_checkpoint(TRUNCATE)");
        for (String statement : statements) {
            if (stopping.getAsBoolean()) {
                return;
            }
            attempt("retention: telemetry maintenance \"" + statement + "\" failed", () -> {
                try (Connection connection = db.telemetry().dataSource().getConnection();
                        Statement plain = connection.createStatement()) {
                    plain.execute(statement);
                }
            });
        }
    }

    /** A few megabytes per write, so that uploads get their turn in between. */
    private void freePages(BooleanSupplier stopping) throws InterruptedException {
        try (var _ = Monitoring.startSpan("incremental_vacuum"); var _ = Monitoring.withoutStatements()) {
            while (!stopping.getAsBoolean() && sqliteFile.freePages(PAGES_PER_WRITE) >= PAGES_PER_WRITE) {
                Thread.sleep(VACUUM_PAUSE);
            }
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
        return jdbc.sql("""
                        DELETE FROM log_records WHERE timestamp <
                        (SELECT timestamp FROM log_records ORDER BY timestamp DESC LIMIT 1 OFFSET :newest)""")
                .param("newest", maxRows - 1).update();
    }
}
