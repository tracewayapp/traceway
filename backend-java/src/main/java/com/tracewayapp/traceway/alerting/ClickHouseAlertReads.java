package com.tracewayapp.traceway.alerting;

import com.tracewayapp.traceway.alerting.EventAlerts.ReportedException;
import com.tracewayapp.traceway.telemetry.ExceptionOwner;
import com.tracewayapp.traceway.telemetry.Impact;
import com.tracewayapp.traceway.telemetry.histogram.Histogram;
import com.tracewayapp.traceway.telemetry.read.ClickHouseHistograms;
import com.tracewayapp.traceway.telemetry.read.ClickHouseSql;
import com.tracewayapp.traceway.telemetry.read.Sql;

import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;
import java.util.UUID;

final class ClickHouseAlertReads implements AlertReads {
    private static final Duration IMPACT_WINDOW = Duration.ofHours(24);

    /** Merges the rows of a distribution for the rules; a dimension the group lacks reads as "". */
    private record Merged(HistogramSeries.Collector series, List<String> groupBy) implements ClickHouseHistograms.Collector {
        @Override
        public void add(long epochSeconds, List<String> values, Histogram histogram, int grainSeconds) {
            Map<String, String> dimensions = new HashMap<>();
            for (int i = 0; i < groupBy.size(); i++) {
                dimensions.put(groupBy.get(i), values.get(i));
            }
            series.add(Instant.ofEpochSecond(epochSeconds), dimensions, histogram);
        }
    }

    private static Sql in(Window w) {
        return Sql.of(" WHERE project_id = ? AND recorded_at >= ? AND recorded_at <= ?", w.projectId(), w.from(), w.to());
    }

    @Override
    public Requests requests(Window w, String endpoint) {
        return ClickHouseSql.first(Sql.of("SELECT count() AS total, countIf(status_code >= 500) AS errors FROM endpoints_v2")
                .add(in(w)).addIf(endpoint != null, " AND endpoint = ?", endpoint),
                row -> new Requests(row.number("total"), row.number("errors")));
    }

    @Override
    public ApdexCounts apdex(Window w) {
        return ClickHouseSql.first(Sql.of("SELECT count() AS total,"
                + " countIf(duration <= 750000000 AND status_code < 500) AS satisfied,"
                + " countIf(duration > 750000000 AND duration <= 1500000000 AND status_code < 500) AS tolerating FROM endpoints_v2")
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

    private static double durationMs(String table, double quantile, Sql where) {
        return ClickHouseSql.first(Sql.of("SELECT quantile(" + quantile + ")(duration / 1000000) AS measured FROM " + table).add(where),
                row -> row.decimal("measured"));
    }

    private static long count(String table, Sql where) {
        return ClickHouseSql.number(Sql.of("SELECT count() FROM " + table).add(where));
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
        return ClickHouseSql.number(Sql.of("SELECT count() FROM (SELECT DISTINCT trace_id, span_id FROM exceptions_v2").add(in(w))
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
        return ClickHouseSql.first(Sql.of("SELECT max(recorded_at) AS last_seen FROM " + table + " WHERE project_id = ?", projectId),
                row -> row.time("last_seen"));
    }

    @Override
    public List<Impact.Input> impact(UUID projectId, long minRequests, Instant now) {
        String good = "750000000 + toInt64(offset_ms) * 1000000";
        String tolerable = "1500000000 + toInt64(offset_ms) * 1000000";
        return ClickHouseSql.list(Sql.of("SELECT endpoint, offset_ms, count() AS total, quantile(0.99)(duration) AS p99,"
                + " countIf(duration <= (" + good + ") AND status_code < 500) AS satisfied,"
                + " countIf(duration > (" + good + ") AND duration <= (" + tolerable + ") AND status_code < 500) AS tolerating,"
                + " countIf(duration > (" + tolerable + ") OR status_code >= 500) AS bad,"
                + " countIf(status_code >= 400 AND status_code < 500) AS client_errors FROM ("
                + "SELECT e.endpoint AS endpoint, e.duration AS duration, e.status_code AS status_code, s.offset_ms AS offset_ms"
                + " FROM endpoints_v2 e LEFT JOIN (SELECT * FROM slow_endpoints FINAL) AS s ON e.endpoint = s.endpoint"
                + " AND e.project_id = s.project_id WHERE e.project_id = ? AND e.recorded_at >= ? AND e.recorded_at <= ?"
                + " AND e.is_stream = 0) GROUP BY endpoint, offset_ms HAVING total >= ?", projectId, now.minus(IMPACT_WINDOW), now,
                minRequests), row -> new Impact.Input(row.text("endpoint"), row.number("total"), row.number("satisfied"),
                        row.number("tolerating"), row.number("bad"), row.number("client_errors"), row.decimal("p99"),
                        row.number("offset_ms")));
    }

    @Override
    public List<MetricSeries.Series> metric(Window w, MetricSeries.Config cfg) {
        Double quantile = HistogramSeries.QUANTILES.get(cfg.aggregation());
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
            sql.addIf(i > 0, " || ? || ", MetricSeries.KEY_SEPARATOR).add("tags[?]", cfg.groupBy().get(i));
        }
        sql.add(" AS group_key, " + value + " AS measured FROM metric_points").add(in(w)).add(" AND name = ?", cfg.metricName());
        new TreeMap<>(cfg.tags()).forEach((key, wanted) -> sql.add(" AND tags[?] = ?", key, wanted));
        return ClickHouseSql.list(sql.add(" GROUP BY group_key ORDER BY group_key LIMIT ?", MetricSeries.MAX_SCANNED),
                row -> new MetricSeries.Series(row.text("group_key"), row.decimal("measured")));
    }

    @Override
    public HistogramSeries.Read histograms(Window w, String metric, long intervalMinutes, Map<String, String> tags,
                                           List<String> groupBy) {
        int minutes = (int) Math.clamp(intervalMinutes, 1, Integer.MAX_VALUE);
        Sql matching = Sql.of("");
        new TreeMap<>(tags).forEach((key, value) -> matching.add(" AND ").add(ClickHouseHistograms.dimension(key)).add(" = ?", value));
        return ClickHouseHistograms.collect(new ClickHouseHistograms.Query(
                new com.tracewayapp.traceway.telemetry.read.Window(w.projectId(), w.from(), w.to()), metric, minutes, matching, groupBy,
                MetricSeries.MAX_SCANNED), () -> new Merged(new HistogramSeries.Collector(minutes, groupBy), groupBy)).series().result();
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
                .add(" AND recorded_at > (SELECT max(archived_at) FROM archived_exceptions FINAL").add(ofHash(projectId, hash)).add(")"));
    }

    @Override
    public Optional<ReportedException> latestException(UUID projectId, String hash) {
        return Optional.ofNullable(ClickHouseSql.first(Sql.of("SELECT id, trace_id, span_id, stack_trace, attributes, app_version,"
                + " server_name, recorded_at FROM exceptions_v2").add(ofHash(projectId, hash)).add(" ORDER BY recorded_at DESC LIMIT 1"),
                row -> {
                    Map<String, String> attributes = row.map("attributes");
                    return new ReportedException(row.uuid("id"), projectId, row.text("trace_id"), row.text("span_id"), hash,
                            row.text("stack_trace"), row.time("recorded_at"), attributes == null ? Map.of() : attributes,
                            row.text("app_version"), row.text("server_name"));
                }));
    }

    @Override
    public Owner owner(ReportedException exception) {
        ExceptionOwner owner = ExceptionOwner.find(exception.projectId(), exception.traceId(), exception.spanId(), exception.recordedAt());
        return owner == null ? Owner.NONE : new Owner(owner.traceType(), owner.name());
    }

    @Override
    public Map<String, Double> conversationCosts(UUID projectId, List<String> conversationIds, Instant since) {
        Map<String, Double> costs = new HashMap<>();
        if (!conversationIds.isEmpty()) {
            ClickHouseSql.list(Sql.of("SELECT conversation_id, sum(total_cost) AS cost FROM ai_traces_v2 WHERE project_id = ?"
                    + " AND recorded_at >= ? AND conversation_id IN (?) GROUP BY conversation_id", projectId, since, conversationIds),
                    row -> costs.put(row.text("conversation_id"), row.decimal("cost")));
        }
        return costs;
    }
}
