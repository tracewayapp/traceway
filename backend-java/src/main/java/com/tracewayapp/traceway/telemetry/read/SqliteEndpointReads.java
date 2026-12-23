package com.tracewayapp.traceway.telemetry.read;

import com.tracewayapp.traceway.db.SqlTimes;
import com.tracewayapp.traceway.queries.text.GoSort;
import com.tracewayapp.traceway.telemetry.Impact;
import com.tracewayapp.traceway.telemetry.model.Endpoint;
import java.sql.SQLException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

public final class SqliteEndpointReads implements EndpointReads {
    private static final String COLUMNS = "id, project_id, endpoint, duration, recorded_at, status_code, body_size, client_ip,"
            + " attributes, app_version, server_name, trace_id, span_id, parent_span_id";
    private static final Set<String> SORTABLE = Set.of("recorded_at", "duration", "status_code", "body_size");
    private static final String OTHER = "Other";
    private static final int CHARTED_ENDPOINTS = 5;

    /** Requests are satisfied within 750 ms and tolerated within 1.5 s, both moved by the endpoint's slow threshold. */
    private static final String GROUPS = """
            SELECT e.endpoint, COUNT(*) AS total, AVG(e.duration) AS avg_duration, MAX(e.recorded_at) AS last_seen,
                COALESCE(s.offset_ms, 0) AS offset_ms,
                SUM(CASE WHEN e.status_code >= 500 THEN 1 ELSE 0 END) AS server_errors,
                SUM(CASE WHEN e.status_code >= 400 AND e.status_code < 500 THEN 1 ELSE 0 END) AS client_errors,
                SUM(CASE WHEN e.duration <= (750000000 + COALESCE(s.offset_ms, 0) * 1000000) AND e.status_code < 500
                    THEN 1 ELSE 0 END) AS satisfied,
                SUM(CASE WHEN e.duration > (750000000 + COALESCE(s.offset_ms, 0) * 1000000)
                    AND e.duration <= (1500000000 + COALESCE(s.offset_ms, 0) * 1000000) AND e.status_code < 500
                    THEN 1 ELSE 0 END) AS tolerating,
                SUM(CASE WHEN e.duration > (1500000000 + COALESCE(s.offset_ms, 0) * 1000000) OR e.status_code >= 500
                    THEN 1 ELSE 0 END) AS bad,
                MAX(e.is_stream) AS is_stream, MAX(e.is_root) AS has_root,
                MAX(CASE WHEN e.is_root = 0 THEN 1 ELSE 0 END) AS has_non_root
            FROM endpoints_v2 e
            LEFT JOIN slow_endpoints s ON e.endpoint = s.endpoint AND e.project_id = s.project_id
            WHERE e.project_id = ? AND e.recorded_at >= ? AND e.recorded_at <= ?""";

    private record Group(String endpoint, long total, double avgDuration, Instant lastSeen, long offsetMs, long serverErrors,
                         long clientErrors, long satisfied, long tolerating, long bad, boolean isStream, boolean hasRoot,
                         boolean hasNonRoot) {
        static Group of(Row row) throws SQLException {
            return new Group(row.text("endpoint"), row.number("total"), row.decimal("avg_duration"), row.time("last_seen"),
                    row.number("offset_ms"), row.number("server_errors"), row.number("client_errors"), row.number("satisfied"),
                    row.number("tolerating"), row.number("bad"), row.flag("is_stream"), row.flag("has_root"),
                    row.flag("has_non_root"));
        }

        Stats stats(double[] durations) {
            if (isStream) {
                return new Stats(endpoint, total, 0, 0, 0, 0, lastSeen,
                        Impact.streamScore(endpoint, total, serverErrors, clientErrors),
                        Impact.streamReason(endpoint, total, serverErrors, clientErrors), true, hasRoot, hasNonRoot);
            }
            double p99 = Percentiles.of(durations, 0.99);
            Impact.Input input = new Impact.Input(endpoint, total, satisfied, tolerating, bad, clientErrors, p99, offsetMs);
            return new Stats(endpoint, total, (long) Percentiles.of(durations, 0.5), (long) Percentiles.of(durations, 0.95),
                    (long) p99, (long) avgDuration, lastSeen, Impact.score(input), Impact.reason(input), false, hasRoot, hasNonRoot);
        }
    }

    /** Whether a request streamed and was a root span is only read where the API shows it. */
    private static Endpoint endpoint(Row row, boolean isStream, boolean isRoot) throws SQLException {
        return new Endpoint(row.uuid("id"), row.uuid("project_id"), row.text("endpoint"), row.number("duration"),
                row.time("recorded_at"), row.integer("status_code"), row.integer("body_size"), row.text("client_ip"),
                row.map("attributes"), row.text("app_version"), row.text("server_name"), row.text("trace_id"),
                row.text("span_id"), row.text("parent_span_id"), isStream, isRoot);
    }

    private static Sql select(String columns, Sql where) {
        return Sql.of("SELECT " + columns + " FROM endpoints_v2 WHERE ").add(where);
    }

    @Override
    public long count(Window window) {
        return select("COUNT(*)", window.where()).number();
    }

    @Override
    public boolean exists(Window window) {
        return Sql.of("SELECT COUNT(*) FROM (").add(select("1", window.where())).add(" LIMIT 1)").number() > 0;
    }

    private static Page<Endpoint> page(Sql where, Page.Request page, String orderBy) {
        long total = select("COUNT(*)", where).number();
        return new Page<>(select(COLUMNS, where).add(" ORDER BY " + orderBy + " LIMIT ? OFFSET ?", page.size(), page.offset())
                .list(row -> endpoint(row, false, false)), total);
    }

    @Override
    public Page<Endpoint> list(Window window, Page.Request page, String orderBy) {
        return page(window.where(), page, new SortOrder(orderBy, "").column(SORTABLE, "recorded_at") + " DESC");
    }

    @Override
    public Page<Endpoint> ofEndpoint(Window window, String endpoint, String search, List<AttributeFilter> filters,
                                     Page.Request page, SortOrder order) {
        Sql where = window.where().add(" AND endpoint = ?", endpoint);
        String text = search.strip();
        where.addIf(!text.isEmpty(), " AND EXISTS (SELECT 1 FROM json_each(endpoints_v2.attributes) AS attr"
                + " WHERE instr(lower(attr.value), lower(?)) > 0)", text);
        for (AttributeFilter filter : filters) {
            where.add(" AND ").add(filter.condition("endpoints_v2"));
        }
        return page(where, page, order.column(SORTABLE, "recorded_at") + " " + order.keyword());
    }

    private static List<Stats> stats(Window window, Sql grouped, NameFilter filter) {
        List<Group> groups = Sql.of(GROUPS, window.projectId(), window.from(), window.to()).add(grouped)
                .add(" GROUP BY e.endpoint").list(Group::of);
        if (groups.isEmpty()) {
            return new ArrayList<>();
        }
        Map<String, double[]> durations = Percentiles.durationsByName(select("endpoint AS name, duration", window.where())
                .add(" AND is_stream = 0").add(filter.and("", "endpoint")));
        List<Stats> stats = new ArrayList<>(groups.size());
        for (Group group : groups) {
            stats.add(group.stats(durations.getOrDefault(group.endpoint(), Percentiles.NONE)));
        }
        return stats;
    }

    @Override
    public Page<Stats> grouped(Window window, NameFilter filter, Page.Request page, SortOrder order) {
        List<Stats> stats = stats(window, filter.and("e.", "endpoint"), filter);
        long total = stats.size();
        Comparator<Stats> comparator = switch (order.by()) {
            case "count" -> Comparator.comparingLong(Stats::count);
            case "p50_duration" -> Comparator.comparingLong(Stats::p50Duration);
            case "p95_duration" -> Comparator.comparingLong(Stats::p95Duration);
            case "p99_duration" -> Comparator.comparingLong(Stats::p99Duration);
            case "avg_duration" -> Comparator.comparingLong(Stats::avgDuration);
            case "last_seen" -> Comparator.comparing(Stats::lastSeen);
            default -> Comparator.comparingDouble(Stats::impact);
        };
        Comparator<Stats> sorted = order.ascending() ? comparator : comparator.reversed();
        GoSort.sort(stats, (a, b) -> sorted.compare(a, b) < 0);
        return new Page<>(Page.cut(stats, page), total);
    }

    @Override
    public List<Stats> worst(Window window, int limit) {
        List<Stats> stats = stats(window, Sql.of(" AND e.is_stream = 0"), NameFilter.NONE);
        GoSort.sort(stats, (a, b) -> a.impact() > b.impact());
        // The dashboard's list does not say which spans are roots.
        return stats.isEmpty() ? null : stats.stream().limit(limit)
                .map(s -> new Stats(s.endpoint(), s.count(), s.p50Duration(), s.p95Duration(), s.p99Duration(), s.avgDuration(),
                        s.lastSeen(), s.impact(), s.impactReason(), false, false, false)).toList();
    }

    @Override
    public DetailStats stats(Window window, String endpoint) {
        record Counts(long count, double avgMs, double errorRate, double satisfiedTolerating, boolean isStream) {}
        Sql where = window.where().add(" AND endpoint = ?", endpoint);
        Counts counts = select("""
                COUNT(*) AS count,
                CASE WHEN COUNT(*) > 0 THEN AVG(duration) / 1000000.0 ELSE 0 END AS avg_ms,
                CASE WHEN COUNT(*) > 0 THEN SUM(CASE WHEN status_code >= 500 THEN 1 ELSE 0 END) * 100.0 / COUNT(*) ELSE 0 END
                    AS error_rate,
                COALESCE(SUM(CASE WHEN duration <= 500000000 AND status_code < 500 THEN 1 ELSE 0 END)
                    + SUM(CASE WHEN duration > 500000000 AND duration <= 2000000000 AND status_code < 500 THEN 1 ELSE 0 END) * 0.5,
                    0) AS satisfied_tolerating,
                COALESCE(MAX(is_stream), 0) AS is_stream""", where)
                .first(row -> new Counts(row.number("count"), row.decimal("avg_ms"), row.decimal("error_rate"),
                        row.decimal("satisfied_tolerating"), row.flag("is_stream")));
        double throughput = counts.count / window.minutes();
        if (counts.isStream) {
            return new DetailStats(counts.count, 0, 0, 0, 0, 0, counts.errorRate, throughput, true);
        }
        double[] durations = Percentiles.durations(select("duration", where).add(" AND is_stream = 0"));
        return new DetailStats(counts.count, counts.avgMs, Percentiles.of(durations, 0.5) / 1e6,
                Percentiles.of(durations, 0.95) / 1e6, Percentiles.of(durations, 0.99) / 1e6,
                counts.count > 0 ? counts.satisfiedTolerating / counts.count : 0, counts.errorRate, throughput, false);
    }

    @Override
    public StackedChart stackedChart(Window window, int intervalMinutes, String metric, NameFilter filter) {
        Sql where = window.where().add(" AND is_stream = 0").add(filter.and("", "endpoint"));
        String bucket = TimePoint.bucket(intervalMinutes) + " AS bucket";
        List<String> top;
        List<ChartPoint> series;
        if (metric.equals("total_time")) {
            top = select("endpoint, COUNT(*) * AVG(duration) / 1000000.0 AS value", where)
                    .add(" GROUP BY endpoint ORDER BY value DESC LIMIT " + CHARTED_ENDPOINTS).list(row -> row.text("endpoint"));
            series = top.isEmpty() ? List.of() : totalTimeSeries(bucket, top, where);
        } else {
            double quantile = switch (metric) {
                case "p95" -> 0.95;
                case "p99" -> 0.99;
                default -> 0.5;
            };
            top = topByPercentile(where, quantile);
            series = top.isEmpty() ? List.of() : percentileSeries(bucket, top, where, quantile);
        }
        List<String> endpoints = new ArrayList<>(top);
        if (series.stream().anyMatch(point -> point.endpoint().equals(OTHER))) {
            endpoints.add(OTHER);
        }
        return new StackedChart(endpoints, series);
    }

    private static List<ChartPoint> totalTimeSeries(String bucket, List<String> top, Sql where) {
        Sql category = Sql.of("CASE ");
        for (String endpoint : top) {
            category.add("WHEN endpoint = ? THEN ? ", endpoint, endpoint);
        }
        return Sql.of("SELECT " + bucket + ", ").add(category).add("ELSE 'Other' END AS category,"
                + " COUNT(*) * AVG(duration) / 1000000.0 AS value FROM endpoints_v2 WHERE ").add(where)
                .add(" GROUP BY bucket, category ORDER BY bucket ASC, category ASC")
                .list(row -> new ChartPoint(TimePoint.bucketTime(row), row.text("category"), row.decimal("value")));
    }

    private static List<String> topByPercentile(Sql where, double quantile) {
        Map<String, double[]> durations = Percentiles.durationsByName(select("endpoint AS name, duration", where));
        return durations.entrySet().stream()
                .sorted(Comparator.comparingDouble((Map.Entry<String, double[]> e) -> Percentiles.of(e.getValue(), quantile))
                        .reversed().thenComparing(Map.Entry::getKey))
                .limit(CHARTED_ENDPOINTS).map(Map.Entry::getKey).toList();
    }

    private static List<ChartPoint> percentileSeries(String bucket, List<String> top, Sql where, double quantile) {
        record Cell(String bucket, String category) {}
        Set<String> charted = new HashSet<>(top);
        Map<Cell, double[]> cells = select(bucket + ", endpoint, duration", where).read(rows -> {
            Row row = new Row(rows);
            Percentiles.Grouped<Cell> grouped = new Percentiles.Grouped<>();
            while (rows.next()) {
                String endpoint = row.text("endpoint");
                grouped.add(new Cell(row.text("bucket"), charted.contains(endpoint) ? endpoint : OTHER),
                        row.decimal("duration"));
            }
            return grouped.sorted();
        });
        return cells.entrySet().stream()
                .map(e -> new ChartPoint(SqlTimes.parse(e.getKey().bucket()), e.getKey().category(),
                         Percentiles.of(e.getValue(), quantile) / 1e6))
                .sorted(Comparator.comparing(ChartPoint::timestamp).thenComparing(ChartPoint::endpoint)).toList();
    }

    @Override
    public Optional<Endpoint> find(UUID projectId, UUID id, Instant recordedAt) {
        Sql where = Sql.of("project_id = ? AND id = ?", projectId, id);
        if (recordedAt != null) {
            where.add(Window.around(recordedAt, Window.TRACE));
        }
        return Optional.ofNullable(select(COLUMNS + ", is_root, is_stream", where).add(" LIMIT 1")
                .first(row -> endpoint(row, row.flag("is_stream"), row.flag("is_root"))));
    }

    @Override
    public List<Endpoint> ofTrace(String traceId, List<UUID> projectIds, Instant recordedAt) {
        return select(COLUMNS + ", is_root", Sql.of("trace_id = ? AND project_id IN ", traceId).addIn(projectIds)
                .add(Window.around(recordedAt, Window.DISTRIBUTED_TRACE))).add(" ORDER BY recorded_at ASC")
                .list(row -> endpoint(row, false, row.flag("is_root")));
    }

    private static List<TimePoint> overTime(int intervalMinutes, String value, Sql where) {
        return TimePoint.read(select(TimePoint.bucket(intervalMinutes) + " AS bucket, " + value + " AS value", where)
                .add(" GROUP BY bucket ORDER BY bucket ASC"));
    }

    @Override
    public List<TimePoint> countOverTime(Window window, int intervalMinutes) {
        return overTime(intervalMinutes, "COUNT(*)", window.where());
    }

    @Override
    public List<TimePoint> averageDurationOverTime(Window window, int intervalMinutes) {
        return overTime(intervalMinutes, "AVG(duration) / 1000000.0", window.where().add(" AND is_stream = 0"));
    }

    @Override
    public List<TimePoint> errorRateOverTime(Window window, int intervalMinutes) {
        return overTime(intervalMinutes, "SUM(CASE WHEN status_code >= 500 THEN 1 ELSE 0 END) * 100.0 / COUNT(*)", window.where());
    }

    @Override
    public Optional<SlowThreshold> slowThreshold(UUID projectId, String endpoint) {
        return Optional.ofNullable(Sql.of("SELECT offset_ms, reason FROM slow_endpoints WHERE project_id = ? AND endpoint = ?",
                projectId, endpoint).first(row -> new SlowThreshold(row.number("offset_ms"), row.text("reason"))));
    }

    @Override
    public void setSlowThreshold(UUID projectId, String endpoint, long offsetMs, String reason) {
        Sql.of("INSERT OR REPLACE INTO slow_endpoints (project_id, endpoint, offset_ms, reason) VALUES (?, ?, ?, ?)",
                projectId, endpoint, offsetMs, reason).execute();
    }
}
