package com.tracewayapp.traceway.repositories.telemetry.clickhouse;

import com.tracewayapp.traceway.config.ClickHouseStorage;
import com.tracewayapp.traceway.db.clickhouse.InsertStatement;
import com.tracewayapp.traceway.db.clickhouse.ResultRows;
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
import com.tracewayapp.traceway.repositories.telemetry.EndpointReads;
import com.tracewayapp.traceway.repositories.telemetry.Sql;
import com.tracewayapp.traceway.repositories.telemetry.SuggestionSource;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import org.springframework.stereotype.Repository;

@Repository
@ClickHouseStorage
public class ClickHouseEndpointReads implements EndpointReads {
    private static final String COLUMNS = "id, project_id, endpoint, duration, recorded_at, status_code, body_size, client_ip,"
            + " attributes, app_version, server_name, trace_id, span_id, parent_span_id";
    private static final Set<String> SORTABLE = Set.of("recorded_at", "duration", "status_code", "body_size");
    private static final Set<String> GROUPS_SORTABLE = Set.of("count", "p50_duration", "p95_duration", "p99_duration",
            "avg_duration", "last_seen", "impact");
    private static final String OTHER = "Other";
    private static final int CHARTED_ENDPOINTS = 5;
    private static final InsertStatement SLOW_ENDPOINT =
            InsertStatement.of("slow_endpoints", "project_id, endpoint, offset_ms, reason", null);

    private static final String STATS = """
            *, total AS count, percentiles[1] AS p50_duration, percentiles[2] AS p95_duration, percentiles[3] AS p99_duration""";
    /**
     * The order of {@link Impact#score} and {@link Impact#streamScore}, in SQL so a page can be cut there. ClickHouse takes
     * longer to analyze it than to read an hour of requests, so only a list in this order has it.
     */
    private static final String IMPACT = """
            , if(is_stream = 1, server_errors, bad) AS failed, failed / total AS rate, client_errors / total AS client_rate,
            p99_duration - offset_ms * 1e6 AS slowness, greatest(
                if(is_stream = 1, 0, 1 - (satisfied + tolerating * 0.5) / total),
                multiIf(rate > 0.33, 0.75, rate > 0.2, 0.5, rate > 0.1, 0.25, 0),
                if(is_stream = 1, 0, multiIf(slowness > 8e9, 0.75, slowness > 6e9, 0.5, slowness > 3e9, 0.25, 0)),
                if(endpoint != 'UNMATCHED' AND total > 10, multiIf(client_rate > 0.5, 0.75, client_rate > 0.25, 0.5, 0), 0),
                multiIf(
                    (rate > 0.1 AND failed >= 500) OR (rate > 0.05 AND failed >= 2000) OR (rate > 0.01 AND failed >= 10000), 0.75,
                    (rate > 0.1 AND failed >= 50) OR (rate > 0.05 AND failed >= 500) OR (rate > 0.01 AND failed >= 2000), 0.5,
                    (rate > 0.05 AND failed >= 50) OR (rate > 0.01 AND failed >= 500), 0.25, 0)) AS impact""";
    /** Requests are satisfied within 750 ms and tolerated within 1.5 s, both moved by the endpoint's slow threshold. */
    private static final String GROUPS = """
            SELECT endpoint, offset_ms, is_stream, count() AS total, quantiles(0.5, 0.95, 0.99)(duration) AS percentiles,
                avg(duration) AS avg_duration, max(recorded_at) AS last_seen,
                countIf(duration <= (750000000 + toInt64(offset_ms) * 1000000) AND status_code < 500) AS satisfied,
                countIf(duration > (750000000 + toInt64(offset_ms) * 1000000)
                    AND duration <= (1500000000 + toInt64(offset_ms) * 1000000) AND status_code < 500) AS tolerating,
                countIf(duration > (1500000000 + toInt64(offset_ms) * 1000000) OR status_code >= 500) AS bad,
                countIf(status_code >= 400 AND status_code < 500) AS client_errors,
                countIf(status_code >= 500) AS server_errors,
                max(is_root) AS has_root, max(if(is_root = 0, 1, 0)) AS has_non_root
            FROM (
                SELECT e.endpoint, e.duration, e.status_code, e.recorded_at, e.is_stream, e.is_root, s.offset_ms AS offset_ms
                FROM endpoints_v2 e
                LEFT JOIN (SELECT endpoint, offset_ms FROM slow_endpoints FINAL WHERE project_id = ?) AS s
                    ON e.endpoint = s.endpoint
                WHERE e.project_id = ? AND e.recorded_at >= ? AND e.recorded_at <= ?""";

    private final ClickHouseSql clickHouseSql;
    private final ClickHouseConditions clickHouseConditions;
    private final ClickHouseSuggestions clickHouseSuggestions;

    ClickHouseEndpointReads(ClickHouseSql clickHouseSql, ClickHouseConditions clickHouseConditions,
            ClickHouseSuggestions clickHouseSuggestions) {
        this.clickHouseSql = clickHouseSql;
        this.clickHouseConditions = clickHouseConditions;
        this.clickHouseSuggestions = clickHouseSuggestions;
    }

    private static Sql groups(String order, Window window) {
        return Sql.of("SELECT " + STATS + (order.equals("impact") ? IMPACT : "") + " FROM (" + GROUPS, window.projectId(),
                window.projectId(), window.from(), window.to());
    }

    private static EndpointStats stats(ResultRows row) {
        String endpoint = row.text("endpoint");
        long total = row.number("total");
        long clientErrors = row.number("client_errors");
        Instant lastSeen = row.time("last_seen");
        boolean hasRoot = row.flag("has_root");
        boolean hasNonRoot = row.flag("has_non_root");
        if (row.flag("is_stream")) {
            return new EndpointStats(endpoint, total, 0, 0, 0, 0, lastSeen,
                    Impact.streamScore(endpoint, total, row.number("server_errors"), clientErrors),
                    Impact.streamReason(endpoint, total, row.number("server_errors"), clientErrors), true, hasRoot, hasNonRoot);
        }
        double p99 = row.decimal("p99_duration");
        Impact.Input input = new Impact.Input(endpoint, total, row.number("satisfied"), row.number("tolerating"),
                row.number("bad"), clientErrors, p99, row.number("offset_ms"));
        return new EndpointStats(endpoint, total, row.number("p50_duration"), row.number("p95_duration"), (long) p99,
                row.number("avg_duration"), lastSeen, Impact.score(input), Impact.reason(input), false, hasRoot, hasNonRoot);
    }

    private static Endpoint endpoint(ResultRows row, boolean isRoot) {
        return new Endpoint(row.uuid("id"), row.uuid("project_id"), row.text("endpoint"), row.number("duration"),
                row.time("recorded_at"), row.integer("status_code"), row.integer("body_size"), row.text("client_ip"),
                row.map("attributes"), row.text("app_version"), row.text("server_name"), row.text("trace_id"),
                row.text("span_id"), row.text("parent_span_id"), false, isRoot);
    }

    private static Sql select(String columns, Sql where) {
        return Sql.of("SELECT " + columns + " FROM endpoints_v2 WHERE ").add(where);
    }

    @Override
    public long count(Window window) {
        return clickHouseSql.number(select("count()", Sql.within(window)));
    }

    /** The LIMIT stops the read at the first matching row, where a count reads every row of the project in the window. */
    @Override
    public boolean exists(Window window) {
        return clickHouseSql.number(Sql.of("SELECT count() FROM (").add(select("1", Sql.within(window))).add(" LIMIT 1)")) > 0;
    }

    private Page<Endpoint> page(Sql where, Page.Request page, String orderBy) {
        long total = clickHouseSql.number(select("count()", where));
        return new Page<>(clickHouseSql.list(select(COLUMNS, where)
                .add(" ORDER BY " + orderBy + " LIMIT ? OFFSET ?", page.size(), page.offset()), row -> endpoint(row, false)), total);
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
        return clickHouseSuggestions.read(wanted, SuggestionSource.ofAttributes(ClickHouseConditions.JSON_ATTRIBUTES),
                Sql.of("endpoints_v2 WHERE ").add(ofEndpoint(window, endpoint, search, filters)));
    }

    private static Sql ofEndpoint(Window window, String endpoint, String search, List<AttributeFilter> filters) {
        String text = search.strip();
        return Sql.within(window).add(" AND endpoint = ?", endpoint)
                .addIf(!text.isEmpty(), " AND "
                        + ClickHouseConditions.anyValueContains(ClickHouseConditions.JSON_ATTRIBUTES), text)
                .add(ClickHouseConditions.matching(filters, ClickHouseConditions.JSON_ATTRIBUTES));
    }

    @Override
    public Page<EndpointStats> grouped(Window window, NameFilter filter, Page.Request page, SortOrder order) {
        String column = order.column(GROUPS_SORTABLE, "impact");
        List<EndpointStats> rows = clickHouseSql.list(groups(column, window)
                .add(ClickHouseConditions.named(filter, "e.", "endpoint"))
                .add(") GROUP BY endpoint, offset_ms, is_stream) ORDER BY " + column + " "
                        + order.keyword() + " LIMIT ? OFFSET ?", page.size(), page.offset()), ClickHouseEndpointReads::stats);
        // An endpoint has two rows when only some of its requests were streams.
        long total = page.isAll(rows) ? rows.stream().map(EndpointStats::endpoint).distinct().count()
                : clickHouseSql.number(select("uniq(endpoint)",
                        Sql.within(window).add(ClickHouseConditions.named(filter, "", "endpoint"))));
        return new Page<>(rows, total);
    }

    @Override
    public List<EndpointStats> worst(Window window, int limit) {
        return clickHouseSql.list(groups("impact", window)
                .add(" AND e.is_stream = 0) GROUP BY endpoint, offset_ms, is_stream) ORDER BY impact DESC LIMIT ?", limit), row -> {
                    EndpointStats s = stats(row);
                    // The dashboard's list does not say which spans are roots.
                    return new EndpointStats(s.endpoint(), s.count(), s.p50Duration(), s.p95Duration(), s.p99Duration(),
                            s.avgDuration(), s.lastSeen(), s.impact(), s.impactReason(), false, false, false);
                });
    }

    @Override
    public EndpointSummary stats(Window window, String endpoint) {
        return clickHouseSql.first(select("""
                count() AS total,
                if(count() > 0, avg(if(is_stream = 0, duration, NULL)) / 1000000, 0) AS avg_ms,
                if(count() > 0, quantile(0.5)(if(is_stream = 0, duration, NULL)) / 1000000, 0) AS p50_ms,
                if(count() > 0, quantile(0.95)(if(is_stream = 0, duration, NULL)) / 1000000, 0) AS p95_ms,
                if(count() > 0, quantile(0.99)(if(is_stream = 0, duration, NULL)) / 1000000, 0) AS p99_ms,
                if(count() > 0, countIf(status_code >= 500) * 100.0 / count(), 0) AS error_rate,
                countIf(duration <= 500000000 AND status_code < 500 AND is_stream = 0)
                    + countIf(duration > 500000000 AND duration <= 2000000000 AND status_code < 500 AND is_stream = 0) * 0.5
                    AS satisfied_tolerating,
                max(is_stream) AS has_stream, countIf(is_stream = 0) AS timed""",
                Sql.within(window).add(" AND endpoint = ?", endpoint)), row -> {
                    long total = row.number("total");
                    double throughput = total / window.minutes();
                    if (row.flag("has_stream")) {
                        return new EndpointSummary(total, 0, 0, 0, 0, 0, row.decimal("error_rate"), throughput, true);
                    }
                    long timed = row.number("timed");
                    return new EndpointSummary(total, row.decimal("avg_ms"), row.decimal("p50_ms"), row.decimal("p95_ms"),
                            row.decimal("p99_ms"), timed > 0 ? row.decimal("satisfied_tolerating") / timed : 0,
                            row.decimal("error_rate"), throughput, false);
                });
    }

    @Override
    public EndpointChart stackedChart(Window window, int intervalMinutes, String metric, NameFilter filter) {
        String value = switch (metric) {
            case "total_time" -> "count() * quantile(0.5)(duration) / 1000000";
            case "p95" -> "quantile(0.95)(duration) / 1000000";
            case "p99" -> "quantile(0.99)(duration) / 1000000";
            default -> "quantile(0.5)(duration) / 1000000";
        } + " AS value";
        Sql where = Sql.within(window).add(" AND is_stream = 0").add(ClickHouseConditions.named(filter, "", "endpoint"));
        List<String> top = clickHouseSql.list(select("endpoint, " + value, where)
                .add(" GROUP BY endpoint ORDER BY value DESC LIMIT " + CHARTED_ENDPOINTS), row -> row.text("endpoint"));
        if (top.isEmpty()) {
            return new EndpointChart(List.of(), List.of());
        }
        Sql query = Sql.of("SELECT " + ClickHouseConditions.bucket(intervalMinutes) + ", multiIf(");
        top.forEach(endpoint -> query.add("endpoint = ?, ?, ", endpoint, endpoint));
        List<EndpointChart.Point> series = clickHouseSql.list(query.add("'" + OTHER + "') AS category, " + value
                + " FROM endpoints_v2 WHERE ").add(where).add(" GROUP BY bucket, category ORDER BY bucket ASC, category ASC"),
                row -> new EndpointChart.Point(row.time("bucket"), row.text("category"), row.decimal("value")));
        List<String> endpoints = new ArrayList<>(top);
        if (series.stream().anyMatch(point -> point.endpoint().equals(OTHER))) {
            endpoints.add(OTHER);
        }
        return new EndpointChart(endpoints, series);
    }

    @Override
    public Optional<Endpoint> find(UUID projectId, UUID id, Instant recordedAt) {
        Sql where = Sql.of("project_id = ? AND id = ?", projectId, id);
        if (recordedAt != null) {
            where.add(Sql.around(recordedAt, Window.TRACE));
        }
        return Optional.ofNullable(clickHouseSql.first(select(COLUMNS + ", is_root", where).add(" LIMIT 1"),
                row -> endpoint(row, row.flag("is_root"))));
    }

    @Override
    public List<Endpoint> ofTrace(String traceId, List<UUID> projectIds, Instant recordedAt) {
        return clickHouseSql.list(select(COLUMNS + ", is_root", Sql.of("trace_id = ? AND project_id IN (?)", traceId, projectIds)
                .add(Sql.around(recordedAt, Window.DISTRIBUTED_TRACE))).add(" ORDER BY recorded_at ASC"),
                row -> endpoint(row, row.flag("is_root")));
    }

    private List<TimePoint> overTime(int intervalMinutes, String value, Sql where) {
        return clickHouseConditions.series(select(ClickHouseConditions.bucket(intervalMinutes) + ", " + value + " AS value",
                where)
                .add(" GROUP BY bucket ORDER BY bucket ASC"));
    }

    @Override
    public List<TimePoint> countOverTime(Window window, int intervalMinutes) {
        return overTime(intervalMinutes, "count()", Sql.within(window));
    }

    @Override
    public List<TimePoint> averageDurationOverTime(Window window, int intervalMinutes) {
        return overTime(intervalMinutes, "avg(duration) / 1000000", Sql.within(window).add(" AND is_stream = 0"));
    }

    @Override
    public List<TimePoint> errorRateOverTime(Window window, int intervalMinutes) {
        return overTime(intervalMinutes, "countIf(status_code >= 500) * 100.0 / count()", Sql.within(window));
    }

    @Override
    public Optional<SlowThreshold> slowThreshold(UUID projectId, String endpoint) {
        return Optional.ofNullable(clickHouseSql.first(Sql.of("SELECT offset_ms, reason FROM slow_endpoints FINAL"
                + " WHERE project_id = ? AND endpoint = ?", projectId, endpoint),
                row -> new SlowThreshold(row.number("offset_ms"), row.text("reason"))));
    }

    @Override
    public void setSlowThreshold(UUID projectId, String endpoint, long offsetMs, String reason) {
        clickHouseSql.execute(Sql.of("ALTER TABLE slow_endpoints DELETE WHERE project_id = ? AND endpoint = ?", projectId,
                endpoint));
        clickHouseSql.insert(SLOW_ENDPOINT, List.of(new SlowThreshold(offsetMs, reason)),
                slow -> new Object[] {projectId, endpoint, slow.offsetMs(), slow.reason()});
    }
}
