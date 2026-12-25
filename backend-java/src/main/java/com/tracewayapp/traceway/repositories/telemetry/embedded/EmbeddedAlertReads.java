package com.tracewayapp.traceway.repositories.telemetry.embedded;

import com.tracewayapp.traceway.config.EmbeddedStorage;
import com.tracewayapp.traceway.db.Database;
import com.tracewayapp.traceway.db.Db;
import com.tracewayapp.traceway.db.Dialect;
import com.tracewayapp.traceway.json.Json;
import com.tracewayapp.traceway.models.notifications.MetricRuleConfig;
import com.tracewayapp.traceway.models.notifications.ReportedException;
import com.tracewayapp.traceway.models.notifications.SeriesValue;
import com.tracewayapp.traceway.models.telemetry.Impact;
import com.tracewayapp.traceway.models.telemetry.histogram.HistogramAggregation;
import com.tracewayapp.traceway.repositories.telemetry.AlertReads;
import java.nio.charset.StandardCharsets;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.core.simple.JdbcClient.StatementSpec;
import org.springframework.stereotype.Repository;
import tools.jackson.core.JacksonException;
import tools.jackson.core.type.TypeReference;

@Repository
@EmbeddedStorage
public class EmbeddedAlertReads implements AlertReads {
    private static final String IN_WINDOW = " WHERE project_id = :project_id AND recorded_at >= :from AND recorded_at <= :to";

    private final JdbcClient jdbc;
    private final Db db;
    private final EmbeddedDialect dialect;

    EmbeddedAlertReads(@Qualifier("telemetry") JdbcClient jdbc, Db db, EmbeddedDialect dialect) {
        this.jdbc = jdbc;
        this.db = db;
        this.dialect = dialect;
    }

    private StatementSpec in(StatementSpec q, Window w) {
        return q.param("project_id", w.projectId().toString()).param("from", bound(w.from())).param("to", bound(w.to()));
    }

    /** On SQLite the trimmed RFC 3339 text the Go server compares with, on DuckDB the time itself. */
    Object bound(Instant time) {
        return db.telemetry().dialect() == Dialect.SQLITE ? Json.formatTime(time) : time;
    }

    private static String named(String column, String value) {
        return value == null ? "" : " AND " + column + " = :name";
    }

    private static StatementSpec name(StatementSpec q, String value) {
        return value == null ? q : q.param("name", value);
    }

    @Override
    public Requests requests(Window w, String endpoint) {
        return name(in(jdbc.sql("SELECT COUNT(*) AS total, COALESCE(SUM(CASE WHEN"
                + " status_code >= 500 THEN 1 ELSE 0 END), 0) AS errors FROM endpoints_v2"
                + IN_WINDOW + named("endpoint", endpoint)),
                w), endpoint).query(Requests.class).single();
    }

    @Override
    public ApdexCounts apdex(Window w) {
        return in(jdbc.sql("SELECT COUNT(*) AS total,"
                + " COALESCE(SUM(CASE WHEN duration <= 750000000 AND status_code < 500 THEN 1 ELSE 0 END), 0) AS satisfied,"
                + " COALESCE(SUM(CASE WHEN duration > 750000000 AND duration <= 1500000000 AND status_code < 500"
                + " THEN 1 ELSE 0 END), 0)"
                + " AS tolerating FROM endpoints_v2" + IN_WINDOW), w).query(ApdexCounts.class).single();
    }

    @Override
    public double endpointLatencyMs(Window w, String endpoint, double quantile) {
        return durationMs("endpoints_v2", "endpoint", w, endpoint, quantile);
    }

    @Override
    public double taskDurationMs(Window w, String task, double quantile) {
        return durationMs("tasks_v2", "task_name", w, task, quantile);
    }

    private double durationMs(String table, String column, Window w, String value, double quantile) {
        double[] sorted = name(in(jdbc.sql("SELECT duration FROM " + table + IN_WINDOW
                + named(column, value) + " ORDER BY duration ASC"), w), value).query(Long.class).list().stream()
                .mapToDouble(ns -> ns / 1e6).toArray();
        return percentile(sorted, sorted.length, quantile);
    }

    static double percentile(double[] sorted, int n, double p) {
        if (n == 0) {
            return 0;
        }
        double index = p * (n - 1);
        int lower = (int) index;
        double fraction = index - lower;
        return lower + 1 >= n ? sorted[lower] : sorted[lower] * (1 - fraction) + sorted[lower + 1] * fraction;
    }

    private long count(String sql, Window w, String value) {
        return name(in(jdbc.sql(sql), w), value).query(Long.class).single();
    }

    @Override
    public long exceptions(Window w) {
        return count("SELECT COUNT(*) FROM exceptions_v2" + IN_WINDOW + " AND is_message = 0", w, null);
    }

    @Override
    public long tasks(Window w, String task) {
        return count("SELECT COUNT(*) FROM tasks_v2" + IN_WINDOW + named("task_name", task), w, task);
    }

    @Override
    public long failedTasks(Window w, String task) {
        return count("SELECT COUNT(*) FROM (SELECT DISTINCT trace_id, span_id FROM exceptions_v2" + IN_WINDOW
                + " AND trace_type = 'task' AND (trace_id, span_id) IN (SELECT trace_id, span_id FROM tasks_v2" + IN_WINDOW
                + named("task_name", task) + ")) AS failed_tasks", w, task);
    }

    @Override
    public Instant lastSeen(UUID projectId, String dataType) {
        String table = switch (dataType) {
            case "endpoints" -> "endpoints_v2";
            case "exceptions" -> "exceptions_v2";
            case "metrics" -> "metric_points";
            default -> "tasks_v2";
        };
        return jdbc.sql("SELECT MAX(recorded_at) FROM " + table
                + " WHERE project_id = :project_id").param("project_id", projectId.toString())
                .query(Instant.class).optional().orElse(null);
    }

    private static final String NEAREST_P99 = "SELECT endpoint, duration FROM (SELECT endpoint, duration,"
            + " ROW_NUMBER() OVER (PARTITION BY endpoint ORDER BY duration) AS rn,"
            + " COUNT(*) OVER (PARTITION BY endpoint) AS cnt FROM endpoints_v2" + IN_WINDOW + " AND is_stream = 0)"
            + " WHERE rn = CAST(0.99 * (cnt - 1) AS INTEGER) + 1";
    private static final String INTERPOLATED_P99 = "SELECT endpoint, CAST(quantile_cont(duration, 0.99) AS BIGINT) AS duration"
            + " FROM endpoints_v2" + IN_WINDOW + " AND is_stream = 0 GROUP BY endpoint";

    @Override
    public List<Impact.Input> impact(UUID projectId, long minRequests, Instant now) {
        record Counts(String endpoint, long total, long offsetMs, long satisfied, long tolerating, long bad, long clientErrors) {}
        record P99(String endpoint, long duration) {}
        Window w = new Window(projectId, now.minus(Duration.ofHours(24)), now);
        List<Counts> counts = in(jdbc.sql("SELECT e.endpoint, COUNT(*) AS total, COALESCE(s.offset_ms, 0) AS offset_ms,"
                + " COALESCE(SUM(CASE WHEN e.duration <= (750000000 + COALESCE(s.offset_ms, 0) * 1000000) AND e.status_code < 500"
                + " THEN 1 ELSE 0 END), 0) AS satisfied,"
                + " COALESCE(SUM(CASE WHEN e.duration > (750000000 + COALESCE(s.offset_ms, 0) * 1000000)"
                + " AND e.duration <= (1500000000 + COALESCE(s.offset_ms, 0) * 1000000) AND e.status_code < 500"
                + " THEN 1 ELSE 0 END), 0) AS tolerating,"
                + " COALESCE(SUM(CASE WHEN e.duration > (1500000000 + COALESCE(s.offset_ms, 0) * 1000000)"
                + " OR e.status_code >= 500 THEN 1 ELSE 0 END), 0) AS bad,"
                + " COALESCE(SUM(CASE WHEN e.status_code >= 400 AND e.status_code < 500 THEN 1 ELSE 0 END), 0) AS client_errors"
                + " FROM endpoints_v2 e LEFT JOIN slow_endpoints s ON e.endpoint = s.endpoint AND e.project_id = s.project_id"
                + " WHERE e.project_id = :project_id AND e.recorded_at >= :from AND e.recorded_at <= :to AND e.is_stream = 0"
                + " GROUP BY e.endpoint, COALESCE(s.offset_ms, 0)"), w).query(Counts.class).list().stream()
                .filter(c -> c.total >= minRequests).toList();
        if (counts.isEmpty()) {
            return List.of();
        }
        Map<String, Long> p99 = new HashMap<>();
        in(jdbc.sql(db.telemetry().dialect() == Dialect.DUCKDB ? INTERPOLATED_P99 : NEAREST_P99), w).query(P99.class)
                .list().forEach(p -> p99.put(p.endpoint, p.duration));
        return counts.stream().map(c -> new Impact.Input(c.endpoint, c.total, c.satisfied, c.tolerating, c.bad,
                c.clientErrors, p99.getOrDefault(c.endpoint, 0L), c.offsetMs)).toList();
    }

    /** The value of an entry of a JSON column, whose key is the named parameter. */
    private String entry(String column, String parameter) {
        return dialect.entry(column).replace("?", ":" + parameter);
    }

    private String tag(String parameter) {
        return entry("tags", parameter);
    }

    @Override
    public List<SeriesValue> metric(Window w, MetricRuleConfig cfg) {
        Map<String, String> args = new HashMap<>();
        List<String> parts = new ArrayList<>();
        for (int i = 0; i < cfg.groupBy().size(); i++) {
            parts.add("COALESCE(" + tag("group" + i) + ", '')");
            args.put("group" + i, cfg.groupBy().get(i));
        }
        String key = parts.isEmpty() ? "''" : String.join(" || :separator || ", parts);
        if (parts.size() > 1) {
            args.put("separator", SeriesValue.KEY_SEPARATOR);
        }
        StringBuilder where = new StringBuilder(IN_WINDOW).append(" AND name = :name");
        int n = 0;
        for (Map.Entry<String, String> tag : new TreeMap<>(cfg.tags()).entrySet()) {
            where.append(" AND ").append(tag("tag" + n)).append(" = :value").append(n);
            args.put("tag" + n, tag.getKey());
            args.put("value" + n++, tag.getValue());
        }
        boolean last = cfg.aggregation().equals("last");
        Double quantile = HistogramAggregation.quantile(cfg.aggregation());
        boolean byValue = last || quantile != null;
        String fn = switch (cfg.aggregation()) {
            case "max", "min", "sum", "count" -> cfg.aggregation();
            default -> "avg";
        };
        String sql = byValue
                ? "SELECT " + key + " AS group_key, value FROM metric_points" + where + " ORDER BY group_key, "
                        + (last ? "recorded_at DESC" : "value ASC")
                : "SELECT " + key + " AS group_key, COALESCE(" + fn + "(value), 0) AS value FROM metric_points" + where
                        + " GROUP BY group_key ORDER BY group_key LIMIT :limit";
        StatementSpec q = in(jdbc.sql(sql), w).param("name", cfg.metricName());
        args.forEach(q::param);
        if (!byValue) {
            return q.param("limit", SeriesValue.MAX_SCANNED)
                    .query((rs, ctx) -> new SeriesValue(rs.getString(1), rs.getDouble(2))).list();
        }
        return q.query((ResultSet rows) -> reduce(rows, quantile));
    }

    /** One value per group: the first row (the newest) without a quantile, else that percentile of the ascending values. */
    private static List<SeriesValue> reduce(ResultSet rows, Double quantile) throws SQLException {
        List<SeriesValue> out = new ArrayList<>();
        double[] values = new double[64];
        int n = 0;
        String current = null;
        while (rows.next()) {
            String key = rows.getString(1);
            if (!key.equals(current)) {
                if (current != null) {
                    out.add(new SeriesValue(current, quantile == null ? values[0] : percentile(values, n, quantile)));
                    if (out.size() >= SeriesValue.MAX_SCANNED) {
                        return out;
                    }
                }
                current = key;
                n = 0;
            }
            if (quantile == null && n > 0) {
                continue;
            }
            if (n == values.length) {
                values = Arrays.copyOf(values, n * 2);
            }
            values[n++] = rows.getDouble(2);
        }
        if (current != null) {
            out.add(new SeriesValue(current, quantile == null ? values[0] : percentile(values, n, quantile)));
        }
        return out;
    }

    private static final String OF_HASH = " WHERE project_id = :project_id AND exception_hash = :hash";

    private long countHash(String sql, UUID projectId, String hash) {
        return jdbc.sql(sql).param("project_id", projectId.toString()).param("hash", hash)
                .query(Long.class).single();
    }

    @Override
    public long occurrences(UUID projectId, String hash) {
        return countHash("SELECT COUNT(*) FROM exceptions_v2" + OF_HASH, projectId, hash);
    }

    @Override
    public boolean isArchived(UUID projectId, String hash) {
        return countHash("SELECT COUNT(*) FROM archived_exceptions" + OF_HASH, projectId, hash) > 0;
    }

    @Override
    public long occurrencesSinceArchive(UUID projectId, String hash) {
        return countHash("SELECT COUNT(*) FROM exceptions_v2" + OF_HASH + " AND recorded_at >"
                + " (SELECT MAX(archived_at) FROM archived_exceptions" + OF_HASH + ")", projectId, hash);
    }

    @Override
    public Optional<ReportedException> latestException(UUID projectId, String hash) {
        return jdbc.sql("SELECT id, trace_id, span_id, stack_trace, attributes, app_version,"
                        + " server_name, recorded_at FROM exceptions_v2" + OF_HASH + " ORDER BY recorded_at DESC LIMIT 1")
                .param("project_id", projectId.toString()).param("hash", hash)
                .query((rs, ctx) -> new ReportedException(UUID.fromString(rs.getString("id")), projectId,
                        rs.getString("trace_id"),
                        rs.getString("span_id"), hash, rs.getString("stack_trace"), Database.storedInstant(rs, "recorded_at"),
                        attributes(rs.getString("attributes")), rs.getString("app_version"), rs.getString("server_name")))
                .optional();
    }

    private static Map<String, String> attributes(String json) {
        if (json == null || json.isEmpty() || json.equals("{}")) {
            return Map.of();
        }
        try {
            Map<String, String> out = Json.decode(json.getBytes(StandardCharsets.UTF_8),
                    new TypeReference<Map<String, String>>() {});
            return out == null ? Map.of() : out;
        } catch (JacksonException e) {
            return Map.of();
        }
    }

    @Override
    public Map<String, Double> conversationCosts(UUID projectId, List<String> conversationIds, Instant since) {
        record Cost(String conversationId, double totalCost) {}
        Map<String, Double> out = new HashMap<>();
        if (!conversationIds.isEmpty()) {
            jdbc.sql("SELECT conversation_id, SUM(total_cost) AS total_cost FROM ai_traces_v2"
                            + " WHERE project_id = :project_id AND recorded_at >= :since AND conversation_id IN (:ids)"
                            + " GROUP BY conversation_id").param("project_id", projectId.toString())
                    .param("since", since).param("ids", conversationIds).query(Cost.class)
                    .list().forEach(c -> out.put(c.conversationId, c.totalCost));
        }
        return out;
    }
}
