package com.tracewayapp.traceway.monitoring.report;

import com.tracewayapp.traceway.config.Log;
import com.tracewayapp.traceway.db.ClickHouse;
import com.tracewayapp.traceway.monitoring.Monitoring;
import java.io.IOException;
import java.math.BigInteger;
import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import tools.jackson.databind.JsonNode;

/** The state of the ClickHouse server: parts, merges, running queries, inserts, disks and memory. */
final class ClickHouseReporter implements Runnable {
    /** The legacy tables are listed because their parts still take capacity while history is kept. */
    private static final List<String> TABLES = List.of("traces", "log_records", "metric_points", "metric_histograms", "spans_v2",
            "exceptions_v2", "endpoints_v2", "tasks_v2", "ai_traces_v2", "spans", "exception_stack_traces", "endpoints", "tasks",
            "ai_traces");
    private static final Duration TICK_DEADLINE = Duration.ofSeconds(10);
    private static final long TRANSIENT_REPORT_NANOS = Duration.ofMinutes(10).toNanos();
    /** What object storage reports as its size. */
    private static final BigInteger UNLIMITED = BigInteger.ONE.shiftLeft(64).subtract(BigInteger.ONE);

    @FunctionalInterface
    private interface Reading {
        void report() throws IOException;
    }

    private final ClickHouse clickhouse;
    private final ReplicaBaselines baselines = new ReplicaBaselines();
    private long deadline;
    private long lastTransientReport = System.nanoTime() - TRANSIENT_REPORT_NANOS;

    ClickHouseReporter(ClickHouse clickhouse) {
        this.clickhouse = clickhouse;
    }

    @Override
    public void run() {
        deadline = System.nanoTime() + TICK_DEADLINE.toNanos();
        // The HTTP client does not tell how many idle connections it keeps, so there is no gauge of those.
        Monitoring.metric("traceway.ch.pool.open", clickhouse.requestsInFlight());
        for (String table : TABLES) {
            attempt("system.parts query for \"" + table + "\"", () -> reportParts(table));
        }
        attempt("system.parts per-partition query", this::reportFullestPartitions);
        attempt("system.merges query", () -> Monitoring.metric("traceway.ch.merges.running",
                rows("SELECT coalesce(count(), 0) AS v FROM system.merges WHERE database = currentDatabase()").getFirst().path("v").asDouble(0)));
        attempt("system.processes query", this::reportRunningQueries);
        attempt("system.events query", this::reportInserts);
        attempt("system.disks query", this::reportDisks);
        attempt("system.metrics MemoryTracking", () -> Monitoring.metric("traceway.ch.memory.tracking_bytes",
                rows("SELECT coalesce(sum(value), 0) AS v FROM system.metrics WHERE metric = 'MemoryTracking'").getFirst().path("v").asDouble(0)));
        attempt("system.asynchronous_metrics OSMemoryAvailable", this::reportAvailableMemory);
    }

    /** One reading that fails leaves the others alone; a server that is away is reported at most every ten minutes. */
    private void attempt(String what, Reading reading) {
        try {
            reading.report();
        } catch (IOException e) {
            boolean passing = !(e instanceof ClickHouse.ClickHouseException refused) || refused.transient_();
            if (passing) {
                long now = System.nanoTime();
                if (now - lastTransientReport < TRANSIENT_REPORT_NANOS) {
                    return;
                }
                lastTransientReport = now;
            }
            Log.error("monitoring: " + what + " failed", e);
        }
    }

    private List<JsonNode> rows(String sql) throws IOException {
        return rows(sql, Map.of());
    }

    private List<JsonNode> rows(String sql, Map<String, Object> params) throws IOException {
        long left = deadline - System.nanoTime();
        if (left <= 0) {
            throw new IOException("deadline exceeded");
        }
        try {
            return clickhouse.query(sql, params, Duration.ofNanos(left));
        } catch (ClickHouse.ClickHouseException e) {
            left = deadline - System.nanoTime();
            if (e.code() != null || !e.transient_() || left <= 0) {
                throw e;
            }
            // A pooled connection the server had closed; a new one usually works.
            return clickhouse.query(sql, params, Duration.ofNanos(left));
        }
    }

    private void reportParts(String table) throws IOException {
        JsonNode row = rows("SELECT coalesce(count(), 0) AS parts, coalesce(sum(rows), 0) AS total FROM system.parts "
                + "WHERE database = currentDatabase() AND table = {table:String} AND active", Map.of("table", table)).getFirst();
        Map<String, String> tags = Map.of("table", table);
        Monitoring.metric("traceway.ch.parts.active", row.path("parts").asDouble(0), tags);
        Monitoring.metric("traceway.ch.parts.rows", row.path("total").asDouble(0), tags);
    }

    private void reportFullestPartitions() throws IOException {
        for (JsonNode row : rows("SELECT table, max(parts) AS fullest FROM (SELECT table, partition, count() AS parts FROM system.parts "
                + "WHERE database = currentDatabase() AND active GROUP BY table, partition) GROUP BY table")) {
            Monitoring.metric("traceway.ch.parts.max_per_partition", row.path("fullest").asDouble(0),
                    Map.of("table", row.path("table").asString("")));
        }
    }

    /**
     * When every insert slows down at once, a long read running at the same moment, and its memory, show why. Both kinds are
     * reported every time, zero when idle, so a chart of them has no gaps.
     */
    private void reportRunningQueries() throws IOException {
        Map<String, JsonNode> byKind = new HashMap<>();
        for (JsonNode row : rows("SELECT if(match(query, '(?i)^\\\\s*insert'), 'insert', 'read') AS kind, count() AS running, "
                + "max(elapsed) AS longest, sum(memory_usage) AS memory FROM system.processes "
                + "WHERE current_database = currentDatabase() AND query_id != queryID() GROUP BY kind")) {
            byKind.put(row.path("kind").asString(""), row);
        }
        for (String kind : List.of("insert", "read")) {
            JsonNode row = byKind.get(kind);
            Map<String, String> tags = Map.of("kind", kind);
            Monitoring.metric("traceway.ch.queries.running", row == null ? 0 : row.path("running").asDouble(0), tags);
            Monitoring.metric("traceway.ch.queries.longest_sec", row == null ? 0 : row.path("longest").asDouble(0), tags);
            Monitoring.metric("traceway.ch.queries.memory_bytes", row == null ? 0 : row.path("memory").asDouble(0), tags);
        }
    }

    /** One query, so the counters and the host name come from the same server. */
    private void reportInserts() throws IOException {
        JsonNode row = rows("SELECT hostName() AS host, sumIf(value, event = 'InsertedRows') AS inserted, "
                + "sumIf(value, event = 'FailedInsertQuery') AS failed, sumIf(value, event = 'DelayedInserts') AS delayed, "
                + "sumIf(value, event = 'RejectedInserts') AS rejected FROM system.events GROUP BY host").getFirst();
        ReplicaBaselines.Counters now = new ReplicaBaselines.Counters(row.path("inserted").asDouble(0), row.path("failed").asDouble(0),
                row.path("delayed").asDouble(0), row.path("rejected").asDouble(0));
        baselines.advance(row.path("host").asString(""), now, Instant.now()).ifPresent(added -> {
            Monitoring.metric("traceway.ch.inserted_rows.delta", added.insertedRows());
            Monitoring.metric("traceway.ch.failed_inserts.delta", added.failedInserts());
            Monitoring.metric("traceway.ch.delayed_inserts.delta", added.delayedInserts());
            Monitoring.metric("traceway.ch.rejected_inserts.delta", added.rejectedInserts());
        });
    }

    private void reportDisks() throws IOException {
        for (JsonNode row : rows("SELECT hostName() AS host, name, free_space, total_space FROM system.disks")) {
            String name = row.path("name").asString("");
            BigInteger total = row.path("total_space").bigIntegerValue();
            if (!canFillUp(name, total)) {
                continue;
            }
            Map<String, String> tags = Map.of("disk", name, "replica", row.path("host").asString(""));
            double free = row.path("free_space").asDouble(0);
            Monitoring.metric("traceway.ch.disk.free_bytes", free, tags);
            Monitoring.metric("traceway.ch.disk.total_bytes", total.doubleValue(), tags);
            Monitoring.metric("traceway.ch.disk.used_pcnt", (total.doubleValue() - free) / total.doubleValue() * 100, tags);
        }
    }

    /** ClickHouse creates a short-lived {@code __tmp_internal_} disk per spilling query, which would be a series each. */
    static boolean canFillUp(String name, BigInteger total) {
        return total.signum() > 0 && !total.equals(UNLIMITED) && !name.startsWith("__tmp_internal_");
    }

    private void reportAvailableMemory() throws IOException {
        double available = rows("SELECT coalesce(sum(value), 0) AS v FROM system.asynchronous_metrics WHERE metric = 'OSMemoryAvailable'")
                .getFirst().path("v").asDouble(0);
        if (available > 0) {
            Monitoring.metric("traceway.ch.memory.os_available_bytes", available);
        }
    }
}
