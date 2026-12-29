package com.tracewayapp.traceway.repositories.telemetry.clickhouse;

import com.tracewayapp.traceway.config.ClickHouseStorage;
import com.tracewayapp.traceway.models.notifications.MetricRuleConfig;
import com.tracewayapp.traceway.models.notifications.ReportedException;
import com.tracewayapp.traceway.models.notifications.SeriesValue;
import com.tracewayapp.traceway.models.telemetry.Impact;
import com.tracewayapp.traceway.models.telemetry.histogram.HistogramAggregation;
import com.tracewayapp.traceway.repositories.telemetry.AlertReads;
import com.tracewayapp.traceway.repositories.telemetry.Sql;
import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;
import java.util.UUID;
import org.springframework.stereotype.Repository;

@Repository
@ClickHouseStorage
public class ClickHouseAlertReads implements AlertReads {
    private static final Duration IMPACT_WINDOW = Duration.ofHours(24);

    private final ClickHouseSql clickHouseSql;

    ClickHouseAlertReads(ClickHouseSql clickHouseSql) {
        this.clickHouseSql = clickHouseSql;
    }

    private static Sql in(Window w) {
        return Sql.of(" WHERE project_id = ? AND recorded_at >= ? AND recorded_at <= ?", w.projectId(), w.from(), w.to());
    }

    @Override
    public Requests requests(Window w, String endpoint) {
        return clickHouseSql.first(Sql.of("SELECT count() AS total, countIf(status_code >= 500) AS errors FROM endpoints_v2")
                .add(in(w)).addIf(endpoint != null, " AND endpoint = ?", endpoint),
                row -> new Requests(row.number("total"), row.number("errors")));
    }

    @Override
    public ApdexCounts apdex(Window w) {
        return clickHouseSql.first(Sql.of("SELECT count() AS total,"
                + " countIf(duration <= 750000000 AND status_code < 500) AS satisfied,"
                + " countIf(duration > 750000000 AND duration <= 1500000000 AND status_code < 500) AS tolerating"
                + " FROM endpoints_v2")
                .add(in(w)), row -> new ApdexCounts(row.number("total"), row.number("satisfied"), row.number("tolerating")));
    }

    @Override
    public double endpointLatencyMs(Window w, String endpoint, double quantile) {
        return durationMs("endpoints_v2", quantile, in(w).addIf(endpoint != null, " AND endpoint = ?", endpoint));
    }

    @Override
    public double taskDurationMs(Window w, String task, double quantile) {
        return durationMs("tasks_v2", quantile, in(w).addIf(task != null, " AND task_name = ?", task));
    }

    private double durationMs(String table, double quantile, Sql where) {
        return clickHouseSql.first(Sql.of("SELECT quantile(" + quantile + ")(duration / 1000000) AS measured FROM " + table)
                .add(where),
                row -> row.decimal("measured"));
    }

    private long count(String table, Sql where) {
        return clickHouseSql.number(Sql.of("SELECT count() FROM " + table).add(where));
    }

    @Override
    public long exceptions(Window w) {
        return count("exceptions_v2", in(w).add(" AND is_message = 0"));
    }

    @Override
    public long tasks(Window w, String task) {
        return count("tasks_v2", in(w).addIf(task != null, " AND task_name = ?", task));
    }

    @Override
    public long failedTasks(Window w, String task) {
        return clickHouseSql.number(Sql.of("SELECT count() FROM (SELECT DISTINCT trace_id, span_id FROM exceptions_v2").add(in(w))
                .add(" AND trace_type = 'task' AND (trace_id, span_id) IN (SELECT trace_id, span_id FROM tasks_v2").add(in(w))
                .addIf(task != null, " AND task_name = ?", task).add("))"));
    }

    /** ClickHouse answers the epoch for a project without rows, which is as silent as null. */
    @Override
    public Instant lastSeen(UUID projectId, String dataType) {
        String table = switch (dataType) {
            case "endpoints" -> "endpoints_v2";
            case "exceptions" -> "exceptions_v2";
            case "metrics" -> "metric_points";
            default -> "tasks_v2";
        };
        return clickHouseSql.first(Sql.of("SELECT max(recorded_at) AS last_seen FROM " + table + " WHERE project_id = ?",
                projectId),
                row -> row.time("last_seen"));
    }

    @Override
    public List<Impact.Input> impact(UUID projectId, long minRequests, Instant now) {
        String good = "750000000 + toInt64(offset_ms) * 1000000";
        String tolerable = "1500000000 + toInt64(offset_ms) * 1000000";
        return clickHouseSql.list(Sql.of("SELECT endpoint, offset_ms, count() AS total, quantile(0.99)(duration) AS p99,"
                + " countIf(duration <= (" + good + ") AND status_code < 500) AS satisfied,"
                + " countIf(duration > (" + good + ") AND duration <= (" + tolerable + ") AND status_code < 500) AS tolerating,"
                + " countIf(duration > (" + tolerable + ") OR status_code >= 500) AS bad,"
                + " countIf(status_code >= 400 AND status_code < 500) AS client_errors FROM ("
                + "SELECT e.endpoint AS endpoint, e.duration AS duration, e.status_code AS status_code, s.offset_ms AS offset_ms"
                + " FROM endpoints_v2 e LEFT JOIN "
                + "(SELECT endpoint, offset_ms FROM slow_endpoints FINAL WHERE project_id = ?) AS s"
                + " ON e.endpoint = s.endpoint WHERE e.project_id = ? AND e.recorded_at >= ? AND e.recorded_at <= ?"
                + " AND e.is_stream = 0) GROUP BY endpoint, offset_ms HAVING total >= ?", projectId, projectId,
                now.minus(IMPACT_WINDOW), now,
                minRequests), row -> new Impact.Input(row.text("endpoint"), row.number("total"), row.number("satisfied"),
                        row.number("tolerating"), row.number("bad"), row.number("client_errors"), row.decimal("p99"),
                        row.number("offset_ms")));
    }

    @Override
    public List<SeriesValue> metric(Window w, MetricRuleConfig cfg) {
        Double quantile = HistogramAggregation.quantile(cfg.aggregation());
        String value = quantile != null ? "quantile(" + quantile + ")(value)" : switch (cfg.aggregation()) {
            case "max", "min", "sum" -> cfg.aggregation() + "(value)";
            case "count" -> "toFloat64(count())";
            case "last" -> "argMax(value, recorded_at)";
            default -> "avg(value)";
        };
        Sql sql = Sql.of("SELECT ");
        if (cfg.groupBy().isEmpty()) {
            sql.add("''");
        }
        for (int i = 0; i < cfg.groupBy().size(); i++) {
            sql.addIf(i > 0, " || ? || ", SeriesValue.KEY_SEPARATOR).add("tags[?]", cfg.groupBy().get(i));
        }
        sql.add(" AS group_key, " + value + " AS measured FROM metric_points").add(in(w)).add(" AND name = ?", cfg.metricName());
        new TreeMap<>(cfg.tags()).forEach((key, wanted) -> sql.add(" AND tags[?] = ?", key, wanted));
        return clickHouseSql.list(sql.add(" GROUP BY group_key ORDER BY group_key LIMIT ?", SeriesValue.MAX_SCANNED),
                row -> new SeriesValue(row.text("group_key"), row.decimal("measured")));
    }

    @Override
    public long occurrences(UUID projectId, String hash) {
        return count("exceptions_v2", ofHash(projectId, hash));
    }

    private static Sql ofHash(UUID projectId, String hash) {
        return Sql.of(" WHERE project_id = ? AND exception_hash = ?", projectId, hash);
    }

    @Override
    public boolean isArchived(UUID projectId, String hash) {
        return count("archived_exceptions FINAL", ofHash(projectId, hash)) > 0;
    }

    @Override
    public long occurrencesSinceArchive(UUID projectId, String hash) {
        return count("exceptions_v2", ofHash(projectId, hash)
                .add(" AND recorded_at > (SELECT max(archived_at) FROM archived_exceptions FINAL")
                .add(ofHash(projectId, hash)).add(")"));
    }

    @Override
    public Optional<ReportedException> latestException(UUID projectId, String hash) {
        return Optional.ofNullable(clickHouseSql.first(Sql.of("SELECT id, trace_id, span_id, stack_trace, attributes,"
                        + " app_version, server_name, recorded_at FROM exceptions_v2")
                        .add(ofHash(projectId, hash)).add(" ORDER BY recorded_at DESC LIMIT 1"),
                row -> {
                    Map<String, String> attributes = row.map("attributes");
                    return new ReportedException(row.uuid("id"), projectId, row.text("trace_id"), row.text("span_id"), hash,
                            row.text("stack_trace"), row.time("recorded_at"), attributes == null ? Map.of() : attributes,
                            row.text("app_version"), row.text("server_name"));
                }));
    }

    @Override
    public Map<String, Double> conversationCosts(UUID projectId, List<String> conversationIds, Instant since) {
        Map<String, Double> costs = new HashMap<>();
        if (!conversationIds.isEmpty()) {
            clickHouseSql.list(Sql.of("SELECT conversation_id, sum(total_cost) AS cost FROM ai_traces_v2 WHERE project_id = ?"
                    + " AND recorded_at >= ? AND conversation_id IN (?) GROUP BY conversation_id",
                    projectId, since, conversationIds),
                    row -> costs.put(row.text("conversation_id"), row.decimal("cost")));
        }
        return costs;
    }
}
