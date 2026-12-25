package com.tracewayapp.traceway.repositories.telemetry.clickhouse;

import com.tracewayapp.traceway.config.ClickHouseStorage;
import com.tracewayapp.traceway.db.clickhouse.InsertStatement;
import com.tracewayapp.traceway.db.clickhouse.ResultRows;
import com.tracewayapp.traceway.models.telemetry.ExceptionStackTrace;
import com.tracewayapp.traceway.models.telemetry.IssueGroup;
import com.tracewayapp.traceway.models.telemetry.Page;
import com.tracewayapp.traceway.models.telemetry.TimePoint;
import com.tracewayapp.traceway.models.telemetry.TrendPoint;
import com.tracewayapp.traceway.models.telemetry.search.IssueSearch;
import com.tracewayapp.traceway.models.telemetry.search.Window;
import com.tracewayapp.traceway.repositories.telemetry.ExceptionReads;
import com.tracewayapp.traceway.repositories.telemetry.Sql;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import org.springframework.stereotype.Repository;

@Repository
@ClickHouseStorage
public class ClickHouseExceptionReads implements ExceptionReads {
    private static final String TRACE_COLUMNS = "id, project_id, trace_id, span_id, trace_type, exception_hash, stack_trace,"
            + " recorded_at, attributes, app_version, server_name, is_message";
    private static final String COLUMNS = TRACE_COLUMNS + ", session_id";
    private static final Set<String> SORTABLE = Set.of("last_seen", "first_seen", "count");
    private static final String ASCENDING = "_asc";
    private static final InsertStatement ARCHIVED =
            InsertStatement.of("archived_exceptions", "project_id, exception_hash", null);

    private final ClickHouseSql clickHouseSql;
    private final ClickHouseConditions clickHouseConditions;

    ClickHouseExceptionReads(ClickHouseSql clickHouseSql, ClickHouseConditions clickHouseConditions) {
        this.clickHouseSql = clickHouseSql;
        this.clickHouseConditions = clickHouseConditions;
    }

    private static ExceptionStackTrace exception(ResultRows row, UUID sessionId) {
        return new ExceptionStackTrace(row.uuid("id"), row.uuid("project_id"), row.text("trace_id"), row.text("span_id"),
                row.text("trace_type"), row.text("exception_hash"), row.text("stack_trace"), row.time("recorded_at"),
                row.map("attributes"), row.text("app_version"), row.text("server_name"), row.flag("is_message"), sessionId);
    }

    private static ExceptionStackTrace exception(ResultRows row) {
        return exception(row, row.uuid("session_id"));
    }

    private static IssueGroup group(ResultRows row) {
        return new IssueGroup(row.text("exception_hash"), row.text("trace"), row.time("last_seen"), row.time("first_seen"),
                row.number("count"), null);
    }

    private static Sql select(String columns, Sql where) {
        return Sql.of("SELECT " + columns + " FROM exceptions_v2 WHERE ").add(where);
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

    /** An archived issue is back once it occurs again. */
    @Override
    public Page<IssueGroup> grouped(Window window, IssueSearch search, Page.Request page, String orderBy) {
        boolean ascending = orderBy.endsWith(ASCENDING);
        String by = ascending ? orderBy.substring(0, orderBy.length() - ASCENDING.length()) : orderBy;
        Sql groups = Sql.of("""
                 FROM exceptions_v2 e
                LEFT JOIN (
                    SELECT exception_hash, max(archived_at) AS archived_at
                    FROM archived_exceptions FINAL WHERE project_id = ?
                    GROUP BY exception_hash
                ) a ON e.exception_hash = a.exception_hash
                WHERE e.project_id = ? AND e.recorded_at >= ? AND e.recorded_at <= ?""",
                window.projectId(), window.projectId(), window.from(), window.to())
                .addIf(!search.text().isEmpty(), " AND positionCaseInsensitive(e.stack_trace, ?) > 0", search.text())
                .addIf(search.type().equals("issues"), " AND e.is_message = 0")
                .addIf(search.type().equals("messages"), " AND e.is_message = 1")
                .add(" GROUP BY e.exception_hash")
                .addIf(!search.includeArchived(), " HAVING any(a.archived_at) IS NULL OR max(e.recorded_at) > any(a.archived_at)");
        long total = clickHouseSql.number(Sql.of("SELECT count() FROM (SELECT e.exception_hash").add(groups).add(")"));
        return new Page<>(clickHouseSql.listOrNull(Sql.of("SELECT e.exception_hash AS exception_hash, any(e.stack_trace) AS trace,"
                + " max(e.recorded_at) AS last_seen, min(e.recorded_at) AS first_seen, count() AS count").add(groups)
                .add(" ORDER BY " + (SORTABLE.contains(by) ? by : "count") + (ascending ? " ASC" : " DESC")
                        + ", e.exception_hash LIMIT ? OFFSET ?", page.size(), page.offset()), ClickHouseExceptionReads::group), total);
    }

    @Override
    public Optional<Occurrences> ofHash(UUID projectId, String hash, Page.Request page) {
        Sql where = Sql.of("project_id = ? AND exception_hash = ?", projectId, hash);
        IssueGroup group = clickHouseSql.first(select("exception_hash, any(stack_trace) AS trace, max(recorded_at) AS last_seen,"
                + " min(recorded_at) AS first_seen, count() AS count", where).add(" GROUP BY exception_hash"),
                ClickHouseExceptionReads::group);
        if (group == null) {
            return Optional.empty();
        }
        return Optional.of(new Occurrences(group, clickHouseSql.listOrNull(select(COLUMNS, where)
                .add(" ORDER BY recorded_at DESC LIMIT ? OFFSET ?", page.size(), page.offset()),
                ClickHouseExceptionReads::exception)));
    }

    @Override
    public List<TimePoint> countOverTime(Window window, int intervalMinutes) {
        return clickHouseConditions.series(select(ClickHouseConditions.bucket(intervalMinutes) + ", count() AS value",
                Sql.within(window)).add(" GROUP BY bucket ORDER BY bucket ASC"));
    }

    @Override
    public Map<String, List<TrendPoint>> hourlyTrends(Window window, Collection<String> hashes) {
        Map<String, List<TrendPoint>> trends = new HashMap<>();
        if (hashes.isEmpty()) {
            return trends;
        }
        clickHouseSql.list(select("exception_hash, toStartOfHour(recorded_at) AS hour, count() AS count",
                Sql.within(window).add(" AND exception_hash IN (?)", hashes))
                .add(" GROUP BY exception_hash, hour ORDER BY exception_hash, hour ASC"), row ->
                trends.computeIfAbsent(row.text("exception_hash"), hash -> new ArrayList<>())
                        .add(new TrendPoint(row.time("hour"), row.number("count"))));
        return trends;
    }

    @Override
    public void archive(UUID projectId, Collection<String> hashes) {
        clickHouseSql.insert(ARCHIVED, List.copyOf(hashes), hash -> new Object[] {projectId, hash});
    }

    /** The mutation is waited for, so the list that is read next already shows the issues. */
    @Override
    public void unarchive(UUID projectId, Collection<String> hashes) {
        if (!hashes.isEmpty()) {
            clickHouseSql.execute(Sql.of("ALTER TABLE archived_exceptions DELETE WHERE project_id = ? AND exception_hash IN (?)"
                    + " SETTINGS mutations_sync = 1", projectId, hashes));
        }
    }

    @Override
    public List<ExceptionStackTrace> ofTrace(UUID projectId, String traceId, Instant recordedAt) {
        Sql where = Sql.of("project_id = ? AND trace_id = ?", projectId, traceId);
        if (recordedAt != null) {
            where.add(Sql.around(recordedAt, Window.TRACE));
        }
        return clickHouseSql.list(select(TRACE_COLUMNS, where).add(" ORDER BY recorded_at ASC"), row -> exception(row, null));
    }

    @Override
    public List<ExceptionStackTrace> errorsOfTrace(String traceId, List<UUID> projectIds, Instant recordedAt) {
        return clickHouseSql.list(select(TRACE_COLUMNS, Sql.of("trace_id = ? AND project_id IN (?) AND is_message = 0",
                traceId, projectIds).add(Sql.around(recordedAt, Window.DISTRIBUTED_TRACE))).add(" ORDER BY recorded_at ASC"),
                row -> exception(row, null));
    }

    @Override
    public Optional<ExceptionStackTrace> find(UUID projectId, UUID id, Instant recordedAt) {
        Sql where = Sql.of("project_id = ? AND id = ?", projectId, id);
        if (recordedAt != null) {
            where.add(Sql.around(recordedAt, Window.TRACE));
        }
        return Optional.ofNullable(clickHouseSql.first(select(COLUMNS, where).add(" LIMIT 1"),
                ClickHouseExceptionReads::exception));
    }

    @Override
    public List<ExceptionStackTrace> ofSession(UUID projectId, UUID sessionId, Instant startedAt) {
        return clickHouseSql.list(select(COLUMNS, Sql.of("project_id = ? AND session_id = ?", projectId, sessionId)
                .add(Sql.around(startedAt, Window.TRACE))).add(" ORDER BY recorded_at ASC"), ClickHouseExceptionReads::exception);
    }
}
