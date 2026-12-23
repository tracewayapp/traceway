package com.tracewayapp.traceway.ops.health;

import com.fasterxml.jackson.databind.JsonNode;
import com.tracewayapp.traceway.db.ClickHouse;

import java.io.IOException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/** The ClickHouse part of {@code GET /api/health/deep}. A query that fails leaves its part at zero. */
record ClickHouseHealth(boolean reachable, long uptimeSec, List<TableParts> partsByTable, long activeMerges,
        double longestMergeSec, List<ServerError> errorsRecent, long memoryUsageBytes, long memoryTotalBytes) {
    record TableParts(String table, long parts) {}

    record ServerError(String name, long value, String lastErrorTime) {}

    static final ClickHouseHealth NONE = new ClickHouseHealth(false, 0, List.of(), 0, 0, List.of(), 0, 0);

    private static final Duration DEADLINE = Duration.ofSeconds(5);

    /** The whole reading gets five seconds, so a stuck server is reported rather than waited for. */
    private static final class Reader {
        private final ClickHouse clickhouse;
        private final long deadline = System.nanoTime() + DEADLINE.toNanos();

        Reader(ClickHouse clickhouse) {
            this.clickhouse = clickhouse;
        }

        List<JsonNode> rows(String sql) throws IOException {
            long left = deadline - System.nanoTime();
            if (left <= 0) {
                throw new IOException("deadline exceeded");
            }
            return clickhouse.query(sql, Map.of(), Duration.ofNanos(left));
        }

        List<JsonNode> rowsOrNone(String sql) {
            try {
                return rows(sql);
            } catch (IOException e) {
                return List.of();
            }
        }

        long number(String sql) {
            List<JsonNode> rows = rowsOrNone(sql);
            return rows.isEmpty() ? 0 : rows.getFirst().path("v").asLong();
        }
    }

    static ClickHouseHealth read(ClickHouse clickhouse) {
        if (clickhouse == null) {
            return NONE;
        }
        Reader reader = new Reader(clickhouse);
        try {
            reader.rows("SELECT 1 AS v");
        } catch (IOException e) {
            return NONE;
        }
        List<TableParts> parts = new ArrayList<>();
        for (JsonNode row : reader.rowsOrNone("SELECT table, sum(rows > 0) AS parts FROM system.parts WHERE active GROUP BY table "
                + "ORDER BY parts DESC")) {
            parts.add(new TableParts(row.path("table").asText(), row.path("parts").asLong()));
        }
        List<JsonNode> merges = reader.rowsOrNone("SELECT count() AS n, coalesce(max(elapsed), 0) AS longest FROM system.merges");
        List<ServerError> errors = new ArrayList<>();
        for (JsonNode row : reader.rowsOrNone("SELECT name, value, toString(last_error_time) AS at FROM system.errors "
                + "WHERE value > 0 ORDER BY last_error_time DESC LIMIT 20")) {
            errors.add(new ServerError(row.path("name").asText(), row.path("value").asLong(), row.path("at").asText()));
        }
        return new ClickHouseHealth(true, reader.number("SELECT toInt64(uptime()) AS v"), parts,
                merges.isEmpty() ? 0 : merges.getFirst().path("n").asLong(),
                merges.isEmpty() ? 0 : merges.getFirst().path("longest").asDouble(), errors,
                reader.number(asynchronousMetric("MemoryResident")), reader.number(asynchronousMetric("OSMemoryTotal")));
    }

    private static String asynchronousMetric(String name) {
        return "SELECT toInt64(value) AS v FROM system.asynchronous_metrics WHERE metric = '" + name + "'";
    }

    long partsCount() {
        return partsByTable.stream().mapToLong(TableParts::parts).sum();
    }
}
