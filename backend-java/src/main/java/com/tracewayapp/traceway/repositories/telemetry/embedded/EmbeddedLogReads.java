package com.tracewayapp.traceway.repositories.telemetry.embedded;

import com.tracewayapp.traceway.config.EmbeddedStorage;
import com.tracewayapp.traceway.json.EncodedJson;
import com.tracewayapp.traceway.models.telemetry.ChartStats;
import com.tracewayapp.traceway.models.telemetry.ListedLog;
import com.tracewayapp.traceway.models.telemetry.LogRecord;
import com.tracewayapp.traceway.models.telemetry.Page;
import com.tracewayapp.traceway.models.telemetry.VisitorPaths;
import com.tracewayapp.traceway.models.telemetry.search.FilterSuggestion;
import com.tracewayapp.traceway.models.telemetry.search.LogSearch;
import com.tracewayapp.traceway.models.telemetry.search.SortOrder;
import com.tracewayapp.traceway.repositories.telemetry.Breadcrumbs;
import com.tracewayapp.traceway.repositories.telemetry.ChartBinning;
import com.tracewayapp.traceway.repositories.telemetry.FieldConditions;
import com.tracewayapp.traceway.repositories.telemetry.LogHistogram;
import com.tracewayapp.traceway.repositories.telemetry.LogReads;
import com.tracewayapp.traceway.repositories.telemetry.Row;
import com.tracewayapp.traceway.repositories.telemetry.SessionEnd;
import com.tracewayapp.traceway.repositories.telemetry.Sql;
import com.tracewayapp.traceway.repositories.telemetry.SuggestionSource;
import com.tracewayapp.traceway.repositories.telemetry.VisitorPathQuery;
import com.tracewayapp.traceway.repositories.telemetry.VisitorPathReader;
import java.sql.SQLException;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.springframework.stereotype.Repository;

@Repository
@EmbeddedStorage
public class EmbeddedLogReads implements LogReads {
    private static final String COLUMNS = "id, project_id, timestamp, trace_id, span_id, trace_flags, severity_text,"
            + " severity_number, service_name, body, resource_schema_url, resource_attributes, scope_schema_url, scope_name,"
            + " scope_version, scope_attributes, log_attributes";
    private static final Set<String> SORTABLE = Set.of("timestamp", "severity_number", "service_name");

    private final EmbeddedSql embeddedSql;
    private final EmbeddedDialect dialect;

    public EmbeddedLogReads(EmbeddedSql embeddedSql, EmbeddedDialect dialect) {
        this.embeddedSql = embeddedSql;
        this.dialect = dialect;
    }

    private static LogRecord record(Row row) throws SQLException {
        return new LogRecord(row.uuid("id"), row.uuid("project_id"), row.time("timestamp"), row.text("trace_id"),
                row.text("span_id"), row.integer("trace_flags"), row.text("severity_text"), row.integer("severity_number"),
                row.text("service_name"), row.text("body"), row.text("resource_schema_url"), row.map("resource_attributes"),
                row.text("scope_schema_url"), row.text("scope_name"), row.text("scope_version"), row.map("scope_attributes"),
                row.map("log_attributes"));
    }

    private static ListedLog listed(Row row) throws SQLException {
        return new ListedLog(row.uuid("id"), row.uuid("project_id"), row.time("timestamp"), row.text("trace_id"),
                row.text("span_id"), row.integer("trace_flags"), row.text("severity_text"), row.integer("severity_number"),
                row.text("service_name"), row.text("body"),
                row.text("resource_schema_url"), attributes(row, "resource_attributes"),
                row.text("scope_schema_url"), row.text("scope_name"), row.text("scope_version"),
                attributes(row, "scope_attributes"), attributes(row, "log_attributes"));
    }

    private static EncodedJson attributes(Row row, String column) throws SQLException {
        return EncodedJson.of(row.json(column));
    }

    private Sql matching(LogSearch search) {
        Sql where = Sql.of("project_id IN ").addIn(search.projectIds())
                .add(" AND timestamp >= ? AND timestamp <= ?", search.from(), search.to())
                .addIf(search.minSeverity() > 0, " AND severity_number >= ?", search.minSeverity())
                .addIf(!search.traceId().isEmpty(), " AND trace_id = ?", search.traceId());
        search.fields().forEach(condition -> where.add(" AND ")
                .add(FieldConditions.of(condition, dialect.textContains(condition.field().column()))));
        for (LogSearch.Attribute attribute : search.attributes()) {
            String column = column(attribute.scope());
            if (column != null) {
                where.add(" AND ").add(condition(column, attribute));
            }
        }
        if (search.search().isEmpty()) {
            return where;
        }
        return switch (search.searchType()) {
            case "service" -> where.add(" AND " + dialect.textContains("service_name"), search.search());
            case "trace" -> where.addIf(search.traceId().isEmpty(), " AND trace_id = ?", search.search());
            default -> where.add(" AND " + dialect.textContains("body"), search.search());
        };
    }

    /** The column of an attribute scope, null for one that does not exist. */
    private static String column(String scope) {
        return switch (scope) {
            case "resource" -> "resource_attributes";
            case "scope" -> "scope_attributes";
            case "log" -> "log_attributes";
            default -> null;
        };
    }

    /** COALESCE keeps the negated conditions true for a log without the attribute, where the value is NULL. */
    private Sql condition(String column, LogSearch.Attribute attribute) {
        String value = dialect.entry(column);
        if (attribute.exists()) {
            return Sql.of(value + (attribute.exclude() ? " IS NULL" : " IS NOT NULL"), attribute.key());
        }
        if (attribute.contains()) {
            return Sql.of("INSTR(LOWER(COALESCE(" + value + ", '')), LOWER(?))" + (attribute.exclude() ? " = 0" : " > 0"),
                    attribute.key(), attribute.value());
        }
        return attribute.exclude() ? Sql.of("COALESCE(" + value + ", '') != ?", attribute.key(), attribute.value())
                : Sql.of(value + " = ?", attribute.key(), attribute.value());
    }

    @Override
    public Page<ListedLog> search(LogSearch search, Page.Request page, SortOrder order) {
        Sql source = Sql.of(" FROM log_records WHERE ").add(matching(search));
        String direction = order.direction().equalsIgnoreCase("asc") ? "ASC" : "DESC";
        return dialect.countAndFetch("logs", COLUMNS, source, source,
                order.column(SORTABLE, "timestamp") + " " + direction + ", id", page, EmbeddedLogReads::listed);
    }

    @Override
    public List<LogHistogram.Counted> histogram(LogSearch search, long stepSeconds) {
        return embeddedSql.list(Sql.of("SELECT " + dialect.bucket("timestamp", stepSeconds) + " AS bucket, " + LogHistogram.LEVEL
                + " AS level, COUNT(*) AS count FROM log_records WHERE ").add(matching(search)).add(" GROUP BY bucket, level"),
                row -> new LogHistogram.Counted(row.number("bucket"), row.integer("level"), row.number("count")));
    }

    @Override
    public Map<UUID, Long> countByProject(LogSearch search) {
        return embeddedSql.read(Sql.of("SELECT project_id, COUNT(*) AS count FROM log_records WHERE ").add(matching(search))
                .add(" GROUP BY project_id"), rows -> {
                    Row row = new Row(rows);
                    Map<UUID, Long> counts = new HashMap<>();
                    while (rows.next()) {
                        counts.put(row.uuid("project_id"), row.number("count"));
                    }
                    return counts;
                });
    }

    @Override
    public List<String> suggest(LogSearch search, FilterSuggestion wanted) {
        return embeddedSql.list(dialect.suggestions(wanted, SuggestionSource.LOGS, Sql.of("log_records WHERE ")
                .add(matching(search))), row -> row.text("candidate"));
    }

    private Sql values(LogSearch.Charted charted, long stepSeconds) {
        return Sql.of("SELECT bucket, " + dialect.chartNumber() + " AS v FROM (SELECT "
                + dialect.bucket("timestamp", stepSeconds) + " AS bucket, " + dialect.entry(column(charted.scope()))
                + " AS raw FROM log_records WHERE ", charted.key()).add(matching(charted.search()))
                .add(") AS attr WHERE raw IS NOT NULL");
    }

    @Override
    public List<ChartStats> chartStats(LogSearch.Charted charted, long stepSeconds) {
        return dialect.chartStats(values(charted, stepSeconds));
    }

    @Override
    public List<ChartBinning.Counted> chartBins(LogSearch.Charted charted, ChartBinning binning) {
        return dialect.chartBins(values(charted, 0), binning);
    }

    /**
     * Names the index: without statistics SQLite prefers the one on project and time, which also serves the order but reads
     * every log of the project in the window.
     */
    @Override
    public List<LogRecord> ofSession(Breadcrumbs query) {
        return query.chronological(embeddedSql.list(Sql.of("SELECT " + COLUMNS + " FROM log_records" + dialect
                .useIndex("idx_log_records_session")
                + " WHERE project_id = ? AND " + dialect.entry("log_attributes", "session.id") + " = ?"
                + " AND timestamp >= ? AND timestamp <= ? AND COALESCE(" + dialect.entry("log_attributes", "event.name")
                + ", '') NOT IN ", query.projectId(), query.sessionId(), query.from(), query.to()).addIn(Breadcrumbs.SKIPPED_EVENTS)
                .add(" ORDER BY timestamp " + query.direction() + " LIMIT ?", query.limit()), EmbeddedLogReads::record));
    }

    @Override
    public VisitorPaths visitorPaths(VisitorPathQuery query) {
        return embeddedSql.read(Sql.of("SELECT session_id, event_name, route, CASE WHEN timestamp < ? THEN 1 ELSE 0 END AS before, "
                + (query.needsAttributes() ? "COALESCE(log_attributes, '')" : "''") + " AS attributes FROM (SELECT id, timestamp, "
                + dialect.entry("log_attributes", "session.id") + " AS session_id, COALESCE("
                + dialect.entry("log_attributes", "event.name") + ", '') AS event_name, log_attributes, COALESCE("
                + dialect.entry("log_attributes", "http.route") + ", '') AS route", query.from()).add("""
                 FROM log_records WHERE project_id = ? AND timestamp >= ? AND timestamp < ?) AS events
                WHERE session_id <> '' AND ((event_name = 'page_view' AND trim(route) <> '')
                    OR event_name IN ('session.start', 'session.end')""",
                query.projectId(), query.from().minus(SessionEnd.MAX_SPAN), query.to()).add(query.filterRows())
                .add(") ORDER BY timestamp, event_name = 'session.end', id LIMIT ?", VisitorPathReader.ROW_LIMIT + 1), rows -> {
                    Row row = new Row(rows);
                    VisitorPathReader reader = new VisitorPathReader(query);
                    while (rows.next()) {
                        reader.add(row.text("session_id"), row.text("event_name"), row.text("route"), row.flag("before"),
                                row.text("attributes"));
                    }
                    return reader.result();
                });
    }
}
