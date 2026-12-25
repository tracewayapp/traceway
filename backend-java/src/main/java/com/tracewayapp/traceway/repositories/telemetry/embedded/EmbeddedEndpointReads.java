package com.tracewayapp.traceway.repositories.telemetry.embedded;

import com.tracewayapp.traceway.config.EmbeddedStorage;
import com.tracewayapp.traceway.models.telemetry.Endpoint;
import com.tracewayapp.traceway.models.telemetry.EndpointChart;
import com.tracewayapp.traceway.models.telemetry.EndpointStats;
import com.tracewayapp.traceway.models.telemetry.EndpointSummary;
import com.tracewayapp.traceway.models.telemetry.Impact;
import com.tracewayapp.traceway.models.telemetry.Page;
import com.tracewayapp.traceway.models.telemetry.SlowThreshold;
import com.tracewayapp.traceway.models.telemetry.TimePoint;
import com.tracewayapp.traceway.models.telemetry.search.AttributeFilter;
import com.tracewayapp.traceway.models.telemetry.search.FilterSuggestion;
import com.tracewayapp.traceway.models.telemetry.search.NameFilter;
import com.tracewayapp.traceway.models.telemetry.search.SortOrder;
import com.tracewayapp.traceway.models.telemetry.search.Window;
import com.tracewayapp.traceway.query.text.UnstableSort;
import com.tracewayapp.traceway.repositories.telemetry.EndpointReads;
import com.tracewayapp.traceway.repositories.telemetry.Row;
import com.tracewayapp.traceway.repositories.telemetry.Sql;
import com.tracewayapp.traceway.repositories.telemetry.SuggestionSource;
import java.sql.SQLException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import org.springframework.stereotype.Repository;

@Repository
@EmbeddedStorage
public class EmbeddedEndpointReads implements EndpointReads {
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

    private final EmbeddedSql embeddedSql;
    private final EmbeddedDialect dialect;

    public EmbeddedEndpointReads(EmbeddedSql embeddedSql, EmbeddedDialect dialect) {
        this.embeddedSql = embeddedSql;
        this.dialect = dialect;
    }

    private record Group(String endpoint, long total, double avgDuration, Instant lastSeen, long offsetMs, long serverErrors,
                         long clientErrors, long satisfied, long tolerating, long bad, boolean isStream, boolean hasRoot,
                         boolean hasNonRoot) {
        static Group of(Row row) throws SQLException {
            return new Group(row.text("endpoint"), row.number("total"), row.decimal("avg_duration"), row.time("last_seen"),
                    row.number("offset_ms"), row.number("server_errors"), row.number("client_errors"), row.number("satisfied"),
                    row.number("tolerating"), row.number("bad"), row.flag("is_stream"), row.flag("has_root"),
                    row.flag("has_non_root"));
        }

        EndpointStats stats(double[] percentiles) {
            if (isStream) {
                return new EndpointStats(endpoint, total, 0, 0, 0, 0, lastSeen,
                        Impact.streamScore(endpoint, total, serverErrors, clientErrors),
                        Impact.streamReason(endpoint, total, serverErrors, clientErrors), true, hasRoot, hasNonRoot);
            }
            double p99 = percentiles[2];
            Impact.Input input = new Impact.Input(endpoint, total, satisfied, tolerating, bad, clientErrors, p99, offsetMs);
            return new EndpointStats(endpoint, total, (long) percentiles[0], (long) percentiles[1],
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
        return embeddedSql.number(select("COUNT(*)", Sql.within(window)));
    }

    @Override
    public boolean exists(Window window) {
        return embeddedSql.number(Sql.of("SELECT COUNT(*) FROM (").add(select("1", Sql.within(window))).add(" LIMIT 1)")) > 0;
    }

    private Page<Endpoint> page(Sql where, Page.Request page, String orderBy) {
        long total = embeddedSql.number(select("COUNT(*)", where));
        return new Page<>(embeddedSql.list(select(COLUMNS, where).add(" ORDER BY " + orderBy + " LIMIT ? OFFSET ?", page.size(),
                page.offset()), row -> endpoint(row, false, false)), total);
    }

    @Override
    public Page<Endpoint> list(Window window, Page.Request page, String orderBy) {
        return page(Sql.within(window), page, new SortOrder(orderBy, "").column(SORTABLE, "recorded_at") + " DESC");
    }

    @Override
    public Page<Endpoint> ofEndpoint(Window window, String endpoint, String search, List<AttributeFilter> filters,
                                     Page.Request page, SortOrder order) {
        return page(ofEndpoint(window, endpoint, search, filters), page,
                order.column(SORTABLE, "recorded_at") + " " + order.keyword());
    }

    @Override
    public List<String> suggest(Window window, String endpoint, String search, List<AttributeFilter> filters,
                                FilterSuggestion wanted) {
        return embeddedSql.list(dialect.suggestions(wanted, SuggestionSource.ofAttributes("attributes"),
                Sql.of("endpoints_v2 WHERE ").add(ofEndpoint(window, endpoint, search, filters))), row -> row.text("candidate"));
    }

    private Sql ofEndpoint(Window window, String endpoint, String search, List<AttributeFilter> filters) {
        Sql where = Sql.within(window).add(" AND endpoint = ?", endpoint);
        String text = search.strip();
        where.addIf(!text.isEmpty(), " AND EXISTS (SELECT 1 FROM json_each(endpoints_v2.attributes) AS attr"
                + " WHERE instr(lower(" + dialect.eachText("attr") + "), lower(?)) > 0)", text);
        for (AttributeFilter filter : filters) {
            where.add(" AND ").add(Conditions.attribute(filter, "endpoints_v2", dialect));
        }
        return where;
    }

    private List<EndpointStats> stats(Window window, Sql grouped, NameFilter filter) {
        List<Group> groups = embeddedSql.list(Sql.of(GROUPS, window.projectId(), window.from(), window.to()).add(grouped)
                .add(" GROUP BY e.endpoint, s.offset_ms"), Group::of);
        if (groups.isEmpty()) {
            return new ArrayList<>();
        }
        Map<String, double[]> percentiles = dialect.percentilesByName(select("endpoint AS name, duration", Sql.within(window))
                .add(" AND is_stream = 0").add(Conditions.name(filter, "", "endpoint")), 0.5, 0.95, 0.99);
        List<EndpointStats> stats = new ArrayList<>(groups.size());
        for (Group group : groups) {
            stats.add(group.stats(percentiles.getOrDefault(group.endpoint(), new double[3])));
        }
        return stats;
    }

    @Override
    public Page<EndpointStats> grouped(Window window, NameFilter filter, Page.Request page, SortOrder order) {
        List<EndpointStats> stats = stats(window, Conditions.name(filter, "e.", "endpoint"), filter);
        long total = stats.size();
        Comparator<EndpointStats> comparator = switch (order.by()) {
            case "count" -> Comparator.comparingLong(EndpointStats::count);
            case "p50_duration" -> Comparator.comparingLong(EndpointStats::p50Duration);
            case "p95_duration" -> Comparator.comparingLong(EndpointStats::p95Duration);
            case "p99_duration" -> Comparator.comparingLong(EndpointStats::p99Duration);
            case "avg_duration" -> Comparator.comparingLong(EndpointStats::avgDuration);
            case "last_seen" -> Comparator.comparing(EndpointStats::lastSeen);
            default -> Comparator.comparingDouble(EndpointStats::impact);
        };
        Comparator<EndpointStats> sorted = order.ascending() ? comparator : comparator.reversed();
        UnstableSort.sort(stats, (a, b) -> sorted.compare(a, b) < 0);
        return new Page<>(Page.cut(stats, page), total);
    }

    @Override
    public List<EndpointStats> worst(Window window, int limit) {
        List<EndpointStats> stats = stats(window, Sql.of(" AND e.is_stream = 0"), NameFilter.NONE);
        UnstableSort.sort(stats, (a, b) -> a.impact() > b.impact());
        // The dashboard's list does not say which spans are roots.
        return stats.isEmpty() ? null : stats.stream().limit(limit)
                .map(s -> new EndpointStats(s.endpoint(), s.count(), s.p50Duration(), s.p95Duration(), s.p99Duration(),
                        s.avgDuration(), s.lastSeen(), s.impact(), s.impactReason(), false, false, false)).toList();
    }

    @Override
    public EndpointSummary stats(Window window, String endpoint) {
        record Counts(long count, double avgMs, double errorRate, double satisfiedTolerating, boolean isStream) {}
        Sql where = Sql.within(window).add(" AND endpoint = ?", endpoint);
        Counts counts = embeddedSql.first(select("""
                COUNT(*) AS count,
                CASE WHEN COUNT(*) > 0 THEN AVG(duration) / 1000000.0 ELSE 0 END AS avg_ms,
                CASE WHEN COUNT(*) > 0 THEN SUM(CASE WHEN status_code >= 500 THEN 1 ELSE 0 END) * 100.0 / COUNT(*) ELSE 0 END
                    AS error_rate,
                COALESCE(SUM(CASE WHEN duration <= 500000000 AND status_code < 500 THEN 1 ELSE 0 END)
                    + SUM(CASE WHEN duration > 500000000 AND duration <= 2000000000 AND status_code < 500 THEN 1 ELSE 0 END) * 0.5,
                    0) AS satisfied_tolerating,
                COALESCE(MAX(is_stream), 0) AS is_stream""", where), row -> new Counts(row.number("count"), row.decimal("avg_ms"), row.decimal("error_rate"),
                        row.decimal("satisfied_tolerating"), row.flag("is_stream")));
        double throughput = counts.count / window.minutes();
        if (counts.isStream) {
            return new EndpointSummary(counts.count, 0, 0, 0, 0, 0, counts.errorRate, throughput, true);
        }
        double[] percentiles = dialect.percentiles(select("duration", where).add(" AND is_stream = 0"), 0.5, 0.95, 0.99);
        return new EndpointSummary(counts.count, counts.avgMs, percentiles[0] / 1e6,
                percentiles[1] / 1e6, percentiles[2] / 1e6,
                counts.count > 0 ? counts.satisfiedTolerating / counts.count : 0, counts.errorRate, throughput, false);
    }

    @Override
    public EndpointChart stackedChart(Window window, int intervalMinutes, String metric, NameFilter filter) {
        Sql where = Sql.within(window).add(" AND is_stream = 0").add(Conditions.name(filter, "", "endpoint"));
        String bucket = dialect.bucket("recorded_at", intervalMinutes * 60L) + " AS bucket";
        List<String> top;
        List<EndpointChart.Point> series;
        if (metric.equals("total_time")) {
            top = embeddedSql.list(select("endpoint, COUNT(*) * AVG(duration) / 1000000.0 AS value", where)
                    .add(" GROUP BY endpoint ORDER BY value DESC LIMIT " + CHARTED_ENDPOINTS), row -> row.text("endpoint"));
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
        return new EndpointChart(endpoints, series);
    }

    private List<EndpointChart.Point> totalTimeSeries(String bucket, List<String> top, Sql where) {
        return embeddedSql.list(Sql.of("SELECT " + bucket + ", ").add(category(top)).add(" AS category,"
                + " COUNT(*) * AVG(duration) / 1000000.0 AS value FROM endpoints_v2 WHERE ").add(where)
                .add(" GROUP BY bucket, category ORDER BY bucket ASC, category ASC"),
                row -> new EndpointChart.Point(EmbeddedDialect.bucketTime(row), row.text("category"), row.decimal("value")));
    }

    private static Sql category(List<String> top) {
        Sql category = Sql.of("CASE ");
        for (String endpoint : top) {
            category.add("WHEN endpoint = ? THEN ? ", endpoint, endpoint);
        }
        return category.add("ELSE '" + OTHER + "' END");
    }

    private List<String> topByPercentile(Sql where, double quantile) {
        Map<String, double[]> percentiles = dialect.percentilesByName(select("endpoint AS name, duration", where), quantile);
        return percentiles.entrySet().stream()
                .sorted(Comparator.comparingDouble((Map.Entry<String, double[]> e) -> e.getValue()[0])
                        .reversed().thenComparing(Map.Entry::getKey))
                .limit(CHARTED_ENDPOINTS).map(Map.Entry::getKey).toList();
    }

    private List<EndpointChart.Point> percentileSeries(String bucket, List<String> top, Sql where, double quantile) {
        record Cell(Instant start, String category) {}
        Sql durations = Sql.of("SELECT " + bucket + ", ").add(category(top)).add(" AS category, duration FROM endpoints_v2 WHERE ")
                .add(where);
        Map<Cell, double[]> cells = dialect.percentiles(durations, "bucket, category",
                row -> new Cell(EmbeddedDialect.bucketTime(row), row.text("category")), quantile);
        return cells.entrySet().stream()
                .map(e -> new EndpointChart.Point(e.getKey().start(), e.getKey().category(), e.getValue()[0] / 1e6))
                .sorted(Comparator.comparing(EndpointChart.Point::timestamp).thenComparing(EndpointChart.Point::endpoint))
                .toList();
    }

    @Override
    public Optional<Endpoint> find(UUID projectId, UUID id, Instant recordedAt) {
        Sql where = Sql.of("project_id = ? AND id = ?", projectId, id);
        if (recordedAt != null) {
            where.add(Sql.around(recordedAt, Window.TRACE));
        }
        return Optional.ofNullable(embeddedSql.first(select(COLUMNS + ", is_root, is_stream", where).add(" LIMIT 1"),
                row -> endpoint(row, row.flag("is_stream"), row.flag("is_root"))));
    }

    @Override
    public List<Endpoint> ofTrace(String traceId, List<UUID> projectIds, Instant recordedAt) {
        return embeddedSql.list(select(COLUMNS + ", is_root", Sql.of("trace_id = ? AND project_id IN ", traceId).addIn(projectIds)
                .add(Sql.around(recordedAt, Window.DISTRIBUTED_TRACE))).add(" ORDER BY recorded_at ASC"),
                row -> endpoint(row, false, row.flag("is_root")));
    }

    private List<TimePoint> overTime(int intervalMinutes, String value, Sql where) {
        String bucket = dialect.bucket("recorded_at", intervalMinutes * 60L);
        return embeddedSql.points(select(bucket + " AS bucket, " + value + " AS value", where)
                .add(" GROUP BY bucket ORDER BY bucket ASC"));
    }

    @Override
    public List<TimePoint> countOverTime(Window window, int intervalMinutes) {
        return overTime(intervalMinutes, "COUNT(*)", Sql.within(window));
    }

    @Override
    public List<TimePoint> averageDurationOverTime(Window window, int intervalMinutes) {
        return overTime(intervalMinutes, "AVG(duration) / 1000000.0", Sql.within(window).add(" AND is_stream = 0"));
    }

    @Override
    public List<TimePoint> errorRateOverTime(Window window, int intervalMinutes) {
        return overTime(intervalMinutes, "SUM(CASE WHEN status_code >= 500 THEN 1 ELSE 0 END) * 100.0 / COUNT(*)", Sql.within(window));
    }

    @Override
    public Optional<SlowThreshold> slowThreshold(UUID projectId, String endpoint) {
        return Optional.ofNullable(embeddedSql.first(Sql.of("SELECT offset_ms, reason FROM slow_endpoints WHERE project_id = ? AND endpoint = ?",
                projectId, endpoint), row -> new SlowThreshold(row.number("offset_ms"), row.text("reason"))));
    }

    @Override
    public void setSlowThreshold(UUID projectId, String endpoint, long offsetMs, String reason) {
        embeddedSql.execute(Sql.of("INSERT OR REPLACE INTO slow_endpoints (project_id, endpoint, offset_ms, reason) VALUES (?, ?, ?, ?)",
                projectId, endpoint, offsetMs, reason));
    }
}
