package com.tracewayapp.traceway.alerting;

import com.fasterxml.jackson.core.type.TypeReference;
import com.tracewayapp.traceway.alerting.EventAlerts.ReportedException;
import com.tracewayapp.traceway.db.Database;
import com.tracewayapp.traceway.db.Db;
import com.tracewayapp.traceway.db.Dialect;
import com.tracewayapp.traceway.json.GoJson;
import com.tracewayapp.traceway.json.RawJson;
import com.tracewayapp.traceway.telemetry.Impact;
import com.tracewayapp.traceway.telemetry.histogram.Histogram;
import com.tracewayapp.traceway.telemetry.read.EmbeddedDialect;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;
import org.jdbi.v3.core.result.ResultIterator;
import org.jdbi.v3.core.statement.Query;
import org.jdbi.v3.core.statement.SqlStatement;

final class EmbeddedAlertReads implements AlertReads {
    private static final Map<String, Double> QUANTILES = Map.of("p50", 0.5, "p75", 0.75, "p90", 0.9, "p95", 0.95, "p99", 0.99);
    private static final String IN_WINDOW = " WHERE project_id = :project_id AND recorded_at >= :from AND recorded_at <= :to";
    private static final Duration TRACE_WINDOW = Duration.ofHours(24);
    private static final int MAX_OWNER_DEPTH = 10000;

    private final EmbeddedDialect dialect;

    EmbeddedAlertReads(EmbeddedDialect dialect) {
        this.dialect = dialect;
    }

    private static Query in(Query q, Window w) {
        return q.bind("project_id", w.projectId().toString()).bind("from", bound(w.from())).bind("to", bound(w.to()));
    }

    /** On SQLite the trimmed RFC 3339 text the Go server compares with, on DuckDB the time itself. */
    static Object bound(Instant time) {
        return Db.telemetry().dialect() == Dialect.SQLITE ? GoJson.formatTime(time) : time;
    }

    private static String named(String column, String value) {
        return value == null ? "" : " AND " + column + " = :name";
    }

    private static <S extends SqlStatement<S>> S name(S q, String value) {
        return value == null ? q : q.bind("name", value);
    }

    @Override
    public Requests requests(Window w, String endpoint) {
        return Db.telemetry().withHandle(h -> name(in(h.createQuery("SELECT COUNT(*) AS total, COALESCE(SUM(CASE WHEN"
                + " status_code >= 500 THEN 1 ELSE 0 END), 0) AS errors FROM endpoints_v2" + IN_WINDOW + named("endpoint", endpoint)),
                w), endpoint).mapTo(Requests.class).one());
    }

    @Override
    public ApdexCounts apdex(Window w) {
        return Db.telemetry().withHandle(h -> in(h.createQuery("SELECT COUNT(*) AS total,"
                + " COALESCE(SUM(CASE WHEN duration <= 750000000 AND status_code < 500 THEN 1 ELSE 0 END), 0) AS satisfied,"
                + " COALESCE(SUM(CASE WHEN duration > 750000000 AND duration <= 1500000000 AND status_code < 500 THEN 1 ELSE 0 END), 0)"
                + " AS tolerating FROM endpoints_v2" + IN_WINDOW), w).mapTo(ApdexCounts.class).one());
    }

    @Override
    public double endpointLatencyMs(Window w, String endpoint, double quantile) {
        return durationMs("endpoints_v2", "endpoint", w, endpoint, quantile);
    }

    @Override
    public double taskDurationMs(Window w, String task, double quantile) {
        return durationMs("tasks_v2", "task_name", w, task, quantile);
    }

    private static double durationMs(String table, String column, Window w, String value, double quantile) {
        double[] sorted = Db.telemetry().withHandle(h -> name(in(h.createQuery("SELECT duration FROM " + table + IN_WINDOW
                + named(column, value) + " ORDER BY duration ASC"), w), value).mapTo(Long.class).stream()
                .mapToDouble(ns -> ns / 1e6).toArray());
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

    private static long count(String sql, Window w, String value) {
        return Db.telemetry().withHandle(h -> name(in(h.createQuery(sql), w), value).mapTo(Long.class).one());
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
        return Db.telemetry().withHandle(h -> h.createQuery("SELECT MAX(recorded_at) FROM " + table
                + " WHERE project_id = :project_id").bind("project_id", projectId.toString())
                .mapTo(Instant.class).findOne()).orElse(null);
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
        return Db.telemetry().withHandle(h -> {
            List<Counts> counts = in(h.createQuery("SELECT e.endpoint, COUNT(*) AS total, COALESCE(s.offset_ms, 0) AS offset_ms,"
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
                    + " GROUP BY e.endpoint, COALESCE(s.offset_ms, 0)"), w).mapTo(Counts.class).stream()
                    .filter(c -> c.total >= minRequests).toList();
            if (counts.isEmpty()) {
                return List.of();
            }
            Map<String, Long> p99 = new HashMap<>();
            in(h.createQuery(Db.telemetry().dialect() == Dialect.DUCKDB ? INTERPOLATED_P99 : NEAREST_P99), w).mapTo(P99.class)
                    .forEach(p -> p99.put(p.endpoint, p.duration));
            return counts.stream().map(c -> new Impact.Input(c.endpoint, c.total, c.satisfied, c.tolerating, c.bad,
                    c.clientErrors, p99.getOrDefault(c.endpoint, 0L), c.offsetMs)).toList();
        });
    }

    /** The value of an entry of a JSON column, whose key is the named parameter. */
    private String entry(String column, String parameter) {
        return dialect.entry(column).replace("?", ":" + parameter);
    }

    private String tag(String parameter) {
        return entry("tags", parameter);
    }

    @Override
    public List<MetricSeries.Series> metric(Window w, MetricSeries.Config cfg) {
        Map<String, String> args = new HashMap<>();
        List<String> parts = new ArrayList<>();
        for (int i = 0; i < cfg.groupBy().size(); i++) {
            parts.add("COALESCE(" + tag("group" + i) + ", '')");
            args.put("group" + i, cfg.groupBy().get(i));
        }
        String key = parts.isEmpty() ? "''" : String.join(" || :separator || ", parts);
        if (parts.size() > 1) {
            args.put("separator", MetricSeries.KEY_SEPARATOR);
        }
        StringBuilder where = new StringBuilder(IN_WINDOW).append(" AND name = :name");
        int n = 0;
        for (Map.Entry<String, String> tag : new TreeMap<>(cfg.tags()).entrySet()) {
            where.append(" AND ").append(tag("tag" + n)).append(" = :value").append(n);
            args.put("tag" + n, tag.getKey());
            args.put("value" + n++, tag.getValue());
        }
        boolean last = cfg.aggregation().equals("last");
        Double quantile = QUANTILES.get(cfg.aggregation());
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
        return Db.telemetry().withHandle(h -> {
            Query q = in(h.createQuery(sql), w).bind("name", cfg.metricName());
            args.forEach(q::bind);
            if (!byValue) {
                return q.bind("limit", MetricSeries.MAX_SCANNED)
                        .map((rs, ctx) -> new MetricSeries.Series(rs.getString(1), rs.getDouble(2))).list();
            }
            return reduce(q, quantile);
        });
    }

    /** One value per group: the first row (the newest) without a quantile, else that percentile of the ascending values. */
    private static List<MetricSeries.Series> reduce(Query q, Double quantile) {
        List<MetricSeries.Series> out = new ArrayList<>();
        double[] values = new double[64];
        int n = 0;
        String current = null;
        try (ResultIterator<MetricSeries.Series> rows = q.map((rs, ctx) -> new MetricSeries.Series(rs.getString(1), rs.getDouble(2)))
                .iterator()) {
            while (rows.hasNext()) {
                MetricSeries.Series row = rows.next();
                if (!row.key().equals(current)) {
                    if (current != null) {
                        out.add(new MetricSeries.Series(current, quantile == null ? values[0] : percentile(values, n, quantile)));
                        if (out.size() >= MetricSeries.MAX_SCANNED) {
                            return out;
                        }
                    }
                    current = row.key();
                    n = 0;
                }
                if (quantile == null && n > 0) {
                    continue;
                }
                if (n == values.length) {
                    values = Arrays.copyOf(values, n * 2);
                }
                values[n++] = row.value();
            }
        }
        if (current != null) {
            out.add(new MetricSeries.Series(current, quantile == null ? values[0] : percentile(values, n, quantile)));
        }
        return out;
    }

    private static final String OF_HASH = " WHERE project_id = :project_id AND exception_hash = :hash";

    private static long countHash(String sql, UUID projectId, String hash) {
        return Db.telemetry().withHandle(h -> h.createQuery(sql).bind("project_id", projectId.toString()).bind("hash", hash)
                .mapTo(Long.class).one());
    }

    @Override
    public HistogramSeries.Read histograms(Window w, String metric, long intervalMinutes, Map<String, String> tags,
                                           List<String> groupBy) {
        // Rows older than the weight column have no weights, so they are read as sampled at the largest weight.
        StringBuilder sql = new StringBuilder("SELECT recorded_at, dims, cnt, total, min_val, max_val, zero_cnt, buckets,"
                + " CASE WHEN weight_squares > 0 THEN weight_squares ELSE cnt * 1000 END AS weight_squares FROM metric_histograms"
                + " WHERE project_id = :project_id AND name = :name AND recorded_at >= :from AND recorded_at <= :to");
        List<String> keys = new ArrayList<>(new TreeMap<>(tags).keySet());
        for (int i = 0; i < keys.size(); i++) {
            sql.append(" AND COALESCE(").append(entry("dims", "tag" + i)).append(", '') = :value").append(i);
        }
        HistogramSeries.Collector series = new HistogramSeries.Collector(intervalMinutes, groupBy);
        Db.telemetry().useHandle(h -> {
            Query q = h.createQuery(sql.toString()).bind("project_id", w.projectId().toString()).bind("name", metric)
                    .bind("from", w.from()).bind("to", w.to());
            for (int i = 0; i < keys.size(); i++) {
                q.bind("tag" + i, keys.get(i)).bind("value" + i, tags.get(keys.get(i)));
            }
            q.map((rs, ctx) -> {
                try {
                    series.add(Database.storedInstant(rs, "recorded_at"), dims(rs.getString(2)), Histogram.restore(rs.getDouble(3),
                            rs.getDouble(4), rs.getDouble(5), rs.getDouble(6), rs.getDouble(7), rs.getString(8), rs.getDouble(9)));
                } catch (IOException e) {
                    throw new IllegalStateException("metric_histograms buckets: " + e.getMessage(), e);
                }
                return "";
            }).forEach(row -> { });
        });
        return series.result();
    }

    private static Map<String, String> dims(String json) {
        try {
            Map<String, String> dims = GoJson.decode(json.getBytes(StandardCharsets.UTF_8), new TypeReference<Map<String, String>>() {});
            return dims == null ? Map.of() : dims;
        } catch (IOException e) {
            return Map.of();
        }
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
        return Db.telemetry().withHandle(h -> h.createQuery("SELECT id, trace_id, span_id, stack_trace, attributes, app_version,"
                        + " server_name, recorded_at FROM exceptions_v2" + OF_HASH + " ORDER BY recorded_at DESC LIMIT 1")
                .bind("project_id", projectId.toString()).bind("hash", hash)
                .map((rs, ctx) -> new ReportedException(UUID.fromString(rs.getString("id")), projectId, rs.getString("trace_id"),
                        rs.getString("span_id"), hash, rs.getString("stack_trace"), Database.storedInstant(rs, "recorded_at"),
                        attributes(rs.getString("attributes")), rs.getString("app_version"), rs.getString("server_name")))
                .findFirst());
    }

    private static Map<String, String> attributes(String json) {
        if (json == null || json.isEmpty() || json.equals("{}")) {
            return Map.of();
        }
        try {
            Map<String, String> out = GoJson.decode(json.getBytes(StandardCharsets.UTF_8),
                    new TypeReference<Map<String, String>>() {});
            return out == null ? Map.of() : out;
        } catch (IOException e) {
            return Map.of();
        }
    }

    /**
     * {@code telemetry.FindExceptionOwner}: the endpoint, task or AI trace whose span the exception was recorded on, or the
     * nearest one above that span.
     */
    @Override
    public Owner owner(ReportedException e) {
        if (e.traceId() == null || e.traceId().isEmpty() || e.spanId() == null || e.spanId().isEmpty()) {
            return Owner.NONE;
        }
        record Row(String spanId, String name) {}
        record Parent(String spanId, String parentSpanId) {}
        return Db.telemetry().withHandle(h -> {
            Map<String, Owner> owners = new HashMap<>();
            // A later table wins a span two of them claim.
            String[][] tables = {{"ai_trace", "ai_traces_v2", "trace_name"}, {"task", "tasks_v2", "task_name"},
                    {"endpoint", "endpoints_v2", "endpoint"}};
            for (String[] t : tables) {
                near(h.createQuery("SELECT span_id, " + t[2] + " AS name FROM " + t[1] + TRACE + " ORDER BY recorded_at ASC"), e)
                        .mapTo(Row.class).forEach(row -> owners.put(row.spanId, new Owner(t[0], row.name)));
            }
            Owner own = owners.get(e.spanId());
            if (own != null || owners.isEmpty()) {
                return own == null ? Owner.NONE : own;
            }
            Map<String, String> parents = new HashMap<>();
            // The one index DuckDB has on spans.
            String traceKey = Db.telemetry().dialect() == Dialect.DUCKDB ? " AND trace_key = :project_id || ':' || :trace_id" : "";
            near(h.createQuery("SELECT span_id, parent_span_id FROM spans_v2" + TRACE + traceKey + " AND parent_span_id <> ''"), e)
                    .mapTo(Parent.class).forEach(p -> parents.put(p.spanId, p.parentSpanId));
            Set<String> visited = new HashSet<>(Set.of(e.spanId()));
            String current = parents.get(e.spanId());
            for (int depth = 0; current != null && depth < MAX_OWNER_DEPTH && visited.add(current); depth++) {
                Owner owner = owners.get(current);
                if (owner != null) {
                    return owner;
                }
                current = parents.get(current);
            }
            return Owner.NONE;
        });
    }

    private static final String TRACE = " WHERE project_id = :project_id AND trace_id = :trace_id AND recorded_at >= :from"
            + " AND recorded_at <= :to";

    private static Query near(Query q, ReportedException e) {
        return q.bind("project_id", e.projectId().toString()).bind("trace_id", e.traceId())
                .bind("from", e.recordedAt().minus(TRACE_WINDOW))
                .bind("to", e.recordedAt().plus(TRACE_WINDOW));
    }

    @Override
    public Map<String, Double> conversationCosts(UUID projectId, List<String> conversationIds, Instant since) {
        record Cost(String conversationId, double totalCost) {}
        Map<String, Double> out = new HashMap<>();
        if (!conversationIds.isEmpty()) {
            Db.telemetry().useHandle(h -> h.createQuery("SELECT conversation_id, SUM(total_cost) AS total_cost FROM ai_traces_v2"
                            + " WHERE project_id = :project_id AND recorded_at >= :since AND conversation_id IN (<ids>)"
                            + " GROUP BY conversation_id").bind("project_id", projectId.toString())
                    .bind("since", since).bindList("ids", conversationIds).mapTo(Cost.class)
                    .forEach(c -> out.put(c.conversationId, c.totalCost)));
        }
        return out;
    }
}
