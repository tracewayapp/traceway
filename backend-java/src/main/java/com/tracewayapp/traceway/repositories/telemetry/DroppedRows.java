package com.tracewayapp.traceway.repositories.telemetry;

import com.tracewayapp.traceway.config.Log;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.TimeUnit;

/** Counts the rows DuckDB does not take and reports them, at most once a minute per table. */
public final class DroppedRows {
    private static final long REPORT_INTERVAL_NANOS = TimeUnit.MINUTES.toNanos(1);
    private static final Map<String, Unreported> TABLES = new HashMap<>();

    private DroppedRows() {}

    private static final class Unreported {
        private long rows;
        private Long reportedAt;
    }

    public static void report(String table, Exception reason) {
        IngestCounters.rowDropped(table);
        long rows;
        synchronized (TABLES) {
            Unreported unreported = TABLES.computeIfAbsent(table, t -> new Unreported());
            unreported.rows++;
            long now = System.nanoTime();
            if (unreported.reportedAt != null && now - unreported.reportedAt < REPORT_INTERVAL_NANOS) {
                return;
            }
            rows = unreported.rows;
            unreported.rows = 0;
            unreported.reportedAt = now;
        }
        Log.error("duckdb " + table + " insert: dropped " + rows + " rows since last report, latest", reason);
    }
}
