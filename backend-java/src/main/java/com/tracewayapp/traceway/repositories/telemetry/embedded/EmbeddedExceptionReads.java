package com.tracewayapp.traceway.repositories.telemetry.embedded;

import com.tracewayapp.traceway.config.EmbeddedStorage;
import com.tracewayapp.traceway.models.telemetry.ExceptionStackTrace;
import com.tracewayapp.traceway.models.telemetry.IssueGroup;
import com.tracewayapp.traceway.models.telemetry.Page;
import com.tracewayapp.traceway.models.telemetry.TimePoint;
import com.tracewayapp.traceway.models.telemetry.TrendPoint;
import com.tracewayapp.traceway.models.telemetry.search.IssueSearch;
import com.tracewayapp.traceway.models.telemetry.search.Window;
import com.tracewayapp.traceway.repositories.telemetry.ExceptionReads;
import com.tracewayapp.traceway.repositories.telemetry.Row;
import com.tracewayapp.traceway.repositories.telemetry.Sql;
import java.sql.SQLException;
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
@EmbeddedStorage
public class EmbeddedExceptionReads implements ExceptionReads {
    private static final String COLUMNS = "id, project_id, trace_id, span_id, trace_type, exception_hash, stack_trace,"
            + " recorded_at, attributes, app_version, server_name, is_message, session_id";
    private static final Set<String> SORTABLE = Set.of("last_seen", "first_seen", "count");
    private static final String ASCENDING = "_asc";

    private final EmbeddedSql embeddedSql;
    private final EmbeddedInserts embeddedInserts;
    private final EmbeddedDialect dialect;

    public EmbeddedExceptionReads(EmbeddedSql embeddedSql, EmbeddedInserts embeddedInserts, EmbeddedDialect dialect) {
        this.embeddedSql = embeddedSql;
        this.embeddedInserts = embeddedInserts;
        this.dialect = dialect;
    }

    private static ExceptionStackTrace exception(Row row) throws SQLException {
        return new ExceptionStackTrace(row.uuid("id"), row.uuid("project_id"), row.text("trace_id"), row.text("span_id"),
                row.text("trace_type"), row.text("exception_hash"), row.text("stack_trace"), row.time("recorded_at"),
                row.map("attributes"), row.text("app_version"), row.text("server_name"), row.flag("is_message"),
                row.uuid("session_id"));
    }

    private static IssueGroup group(Row row) throws SQLException {
        return new IssueGroup(row.text("exception_hash"), row.text("stack_trace"), row.time("last_seen"), row.time("first_seen"),
                row.number("count"), null);
    }

    private static Sql select(String columns, Sql where) {
        return Sql.of("SELECT " + columns + " FROM exceptions_v2 WHERE ").add(where);
    }

    @Override
    public long count(Window window) {
        return embeddedSql.number(select("COUNT(*)", Sql.within(window)));
    }

    @Override
    public boolean exists(Window window) {
        return embeddedSql.number(Sql.of("SELECT COUNT(*) FROM (").add(select("1", Sql.within(window))).add(" LIMIT 1)")) > 0;
    }

    @Override
    public Page<IssueGroup> grouped(Window window, IssueSearch search, Page.Request page, String orderBy) {
        boolean ascending = orderBy.endsWith(ASCENDING);
        String by = ascending ? orderBy.substring(0, orderBy.length() - ASCENDING.length()) : orderBy;
        Sql groups = Sql.of("""
                 FROM exceptions_v2 e
                LEFT JOIN (
                    SELECT exception_hash, MAX(archived_at) AS archived_at
                    FROM archived_exceptions WHERE project_id = ?
                    GROUP BY exception_hash
                ) a ON e.exception_hash = a.exception_hash
                WHERE e.project_id = ? AND e.recorded_at >= ? AND e.recorded_at <= ?""",
                window.projectId(), window.projectId(), window.from(), window.to())
                .addIf(!search.text().isEmpty(), " AND INSTR(LOWER(e.stack_trace), LOWER(?)) > 0", search.text())
                .addIf(search.type().equals("issues"), " AND e.is_message = 0")
                .addIf(search.type().equals("messages"), " AND e.is_message = 1")
                .add(" GROUP BY e.exception_hash")
                .addIf(!search.includeArchived(), " HAVING max_archived_at IS NULL OR MAX(e.recorded_at) > max_archived_at");
        Sql counted = Sql.of(" FROM (SELECT e.exception_hash, MAX(a.archived_at) AS max_archived_at").add(groups).add(") AS matched");
        Page<IssueGroup> found = dialect.page("e.exception_hash, " + dialect.any("e.stack_trace") + " AS stack_trace, MAX(e.recorded_at) AS last_seen,"
                + " MIN(e.recorded_at) AS first_seen, COUNT(*) AS count, MAX(a.archived_at) AS max_archived_at", counted, groups,
                (SORTABLE.contains(by) ? by : "count") + (ascending ? " ASC" : " DESC")
                        + ", e.exception_hash", page, EmbeddedExceptionReads::group);
        return found.rows() == null ? new Page<>(List.of(), 0) : found;
    }

    @Override
    public Optional<Occurrences> ofHash(UUID projectId, String hash, Page.Request page) {
        Sql where = Sql.of("project_id = ? AND exception_hash = ?", projectId, hash);
        IssueGroup group = embeddedSql.first(select("exception_hash, " + dialect
                .any("stack_trace") + " AS stack_trace, MAX(recorded_at) AS last_seen, MIN(recorded_at) AS first_seen,"
                + " COUNT(*) AS count", where).add(" GROUP BY exception_hash"), EmbeddedExceptionReads::group);
        if (group == null) {
            return Optional.empty();
        }
        return Optional.of(new Occurrences(group, embeddedSql.list(select(COLUMNS, where)
                .add(" ORDER BY recorded_at DESC LIMIT ? OFFSET ?", page.size(), page.offset()),
                EmbeddedExceptionReads::exception)));
    }

    @Override
    public List<TimePoint> countOverTime(Window window, int intervalMinutes) {
        String bucket = dialect.bucket("recorded_at", intervalMinutes * 60L);
        return embeddedSql.points(select(bucket + " AS bucket, COUNT(*) AS value", Sql.within(window))
                .add(" GROUP BY bucket ORDER BY bucket ASC"));
    }

    @Override
    public Map<String, List<TrendPoint>> hourlyTrends(Window window, Collection<String> hashes) {
        Map<String, List<TrendPoint>> trends = new HashMap<>();
        if (hashes.isEmpty()) {
            return trends;
        }
        return embeddedSql.read(select("exception_hash, " + dialect.bucket("recorded_at", 3600) + " AS bucket, COUNT(*) AS count",
                Sql.within(window).add(" AND exception_hash IN ").addIn(hashes))
                .add(" GROUP BY exception_hash, bucket ORDER BY exception_hash, bucket ASC"), rows -> {
                    Row row = new Row(rows);
                    while (rows.next()) {
                        trends.computeIfAbsent(row.text("exception_hash"), hash -> new ArrayList<>())
                                .add(new TrendPoint(EmbeddedDialect.bucketTime(row), row.number("count")));
                    }
                    return trends;
                });
    }

    @Override
    public void archive(UUID projectId, Collection<String> hashes) {
        Instant now = Instant.now();
        embeddedInserts.run("INSERT OR REPLACE INTO archived_exceptions (project_id, exception_hash, archived_at) VALUES (?, ?, ?)",
                hashes, hash -> new Object[] {projectId, hash, now});
    }

    @Override
    public void unarchive(UUID projectId, Collection<String> hashes) {
        if (!hashes.isEmpty()) {
            embeddedSql.execute(Sql.of("DELETE FROM archived_exceptions WHERE project_id = ? AND exception_hash IN ", projectId)
                    .addIn(hashes));
        }
    }

    @Override
    public List<ExceptionStackTrace> ofTrace(UUID projectId, String traceId, Instant recordedAt) {
        Sql where = Sql.of("project_id = ? AND trace_id = ?", projectId, traceId);
        if (recordedAt != null) {
            where.add(Sql.around(recordedAt, Window.TRACE));
        }
        return embeddedSql.list(select(COLUMNS, where).add(" ORDER BY recorded_at ASC"), EmbeddedExceptionReads::exception);
    }

    @Override
    public List<ExceptionStackTrace> errorsOfTrace(String traceId, List<UUID> projectIds, Instant recordedAt) {
        return embeddedSql.list(select(COLUMNS, Sql.of("trace_id = ? AND project_id IN ", traceId).addIn(projectIds)
                .add(" AND is_message = 0")
                .add(Sql.around(recordedAt, Window.DISTRIBUTED_TRACE))).add(" ORDER BY recorded_at ASC"),
                EmbeddedExceptionReads::exception);
    }

    @Override
    public Optional<ExceptionStackTrace> find(UUID projectId, UUID id, Instant recordedAt) {
        Sql where = Sql.of("project_id = ? AND id = ?", projectId, id);
        if (recordedAt != null) {
            where.add(Sql.around(recordedAt, Window.TRACE));
        }
        return Optional.ofNullable(embeddedSql.first(select(COLUMNS, where).add(" LIMIT 1"), EmbeddedExceptionReads::exception));
    }

    /**
     * The plain {@code session_id = ?} is what lets SQLite use the partial index on session ids; an IS, IN or COALESCE
     * falls back to a scan of the whole project.
     */
    @Override
    public List<ExceptionStackTrace> ofSession(UUID projectId, UUID sessionId, Instant startedAt) {
        return embeddedSql.list(select(COLUMNS, Sql.of("project_id = ? AND session_id = ?", projectId, sessionId)
                .add(Sql.around(startedAt, Window.TRACE))).add(" ORDER BY recorded_at ASC"),
                EmbeddedExceptionReads::exception);
    }
}
