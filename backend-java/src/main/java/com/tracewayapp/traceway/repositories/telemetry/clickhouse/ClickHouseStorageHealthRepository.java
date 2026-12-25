package com.tracewayapp.traceway.repositories.telemetry.clickhouse;

import com.tracewayapp.traceway.config.ClickHouseStorage;
import com.tracewayapp.traceway.db.ClickHouse;
import com.tracewayapp.traceway.db.Db;
import com.tracewayapp.traceway.models.health.ClickHouseHealth;
import com.tracewayapp.traceway.models.health.ClickHouseHealth.ServerError;
import com.tracewayapp.traceway.models.health.ClickHouseHealth.TableParts;
import com.tracewayapp.traceway.models.health.DuckDbStats;
import com.tracewayapp.traceway.repositories.telemetry.StorageHealthRepository;
import java.io.IOException;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import org.jspecify.annotations.Nullable;
import org.springframework.stereotype.Repository;
import tools.jackson.databind.JsonNode;

@Repository
@ClickHouseStorage
public class ClickHouseStorageHealthRepository implements StorageHealthRepository {
    private static final Duration DEADLINE = Duration.ofSeconds(5);

    private final Db db;

    ClickHouseStorageHealthRepository(Db db) {
        this.db = db;
    }

    /** The whole reading gets five seconds, so a stuck server is reported rather than waited for. */
    private record Reader(ClickHouse clickHouse, long deadline) {
        List<JsonNode> rows(String sql) throws IOException {
            long left = deadline - System.nanoTime();
            if (left <= 0) {
                throw new IOException("deadline exceeded");
            }
            return clickHouse.query(sql, Map.of(), Duration.ofNanos(left));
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
            return rows.isEmpty() ? 0 : rows.getFirst().path("v").asLong(0);
        }

        long asynchronousMetric(String name) {
            return number("SELECT toInt64(value) AS v FROM system.asynchronous_metrics WHERE metric = '" + name + "'");
        }
    }

    @Override
    public ClickHouseHealth clickHouse() {
        Reader reader = new Reader(db.clickhouse(), System.nanoTime() + DEADLINE.toNanos());
        try {
            reader.rows("SELECT 1 AS v");
        } catch (IOException e) {
            return ClickHouseHealth.NONE;
        }
        List<TableParts> parts = reader.rowsOrNone("SELECT table, sum(rows > 0) AS parts FROM system.parts WHERE active "
                        + "GROUP BY table ORDER BY parts DESC").stream()
                .map(row -> new TableParts(row.path("table").asString(""), row.path("parts").asLong(0))).toList();
        List<JsonNode> merges = reader.rowsOrNone("SELECT count() AS n, coalesce(max(elapsed), 0) AS longest FROM system.merges");
        List<ServerError> errors = reader.rowsOrNone("SELECT name, value, toString(last_error_time) AS at FROM system.errors "
                        + "WHERE value > 0 ORDER BY last_error_time DESC LIMIT 20").stream()
                .map(row -> new ServerError(row.path("name").asString(""), row.path("value").asLong(0), row.path("at").asString("")))
                .toList();
        return new ClickHouseHealth(true, reader.number("SELECT toInt64(uptime()) AS v"), parts,
                merges.isEmpty() ? 0 : merges.getFirst().path("n").asLong(0),
                merges.isEmpty() ? 0 : merges.getFirst().path("longest").asDouble(0), errors,
                reader.asynchronousMetric("MemoryResident"), reader.asynchronousMetric("OSMemoryTotal"));
    }

    @Override
    public @Nullable DuckDbStats duckDb() {
        return null;
    }
}
