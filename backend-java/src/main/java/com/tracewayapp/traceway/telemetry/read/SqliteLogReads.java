package com.tracewayapp.traceway.telemetry.read;

import com.tracewayapp.traceway.db.SqlTimes;
import com.tracewayapp.traceway.monitoring.Monitoring;
import com.tracewayapp.traceway.monitoring.TracedSpan;
import com.tracewayapp.traceway.telemetry.model.LogRecord;
import java.sql.SQLException;
import java.util.List;
import java.util.Set;

public final class SqliteLogReads implements LogReads {
    private static final String COLUMNS = "id, project_id, timestamp, trace_id, span_id, trace_flags, severity_text,"
            + " severity_number, service_name, body, resource_schema_url, resource_attributes, scope_schema_url, scope_name,"
            + " scope_version, scope_attributes, log_attributes";
    private static final Set<String> SORTABLE = Set.of("timestamp", "severity_number", "service_name");

    private static LogRecord record(Row row) throws SQLException {
        return stored(row).decoded();
    }

    private static Stored stored(Row row) throws SQLException {
        return new Stored(new LogRecord(row.uuid("id"), row.uuid("project_id"), row.time("timestamp"), row.text("trace_id"),
                row.text("span_id"), row.integer("trace_flags"), row.text("severity_text"), row.integer("severity_number"),
                row.text("service_name"), row.text("body"), row.text("resource_schema_url"), null, row.text("scope_schema_url"),
                row.text("scope_name"), row.text("scope_version"), null, null),
                row.text("resource_attributes"), row.text("scope_attributes"), row.text("log_attributes"));
    }

    /** A row whose attributes are still JSON. */
    private record Stored(LogRecord log, String resourceAttributes, String scopeAttributes, String logAttributes) {
        LogRecord decoded() {
            return log.withAttributes(Row.attributes(resourceAttributes), Row.attributes(scopeAttributes),
                    Row.attributes(logAttributes));
        }
    }

    private static Sql matching(LogSearch search) {
        Sql where = Sql.of("project_id IN ").addIn(search.projectIds())
                .add(" AND timestamp >= ? AND timestamp <= ?", search.from(), search.to())
                .addIf(search.minSeverity() > 0, " AND severity_number >= ?", search.minSeverity())
                .addIf(!search.serviceName().isEmpty(), " AND service_name = ?", search.serviceName())
                .addIf(!search.traceId().isEmpty(), " AND trace_id = ?", search.traceId())
                .addIf(!search.spanId().isEmpty(), " AND span_id = ?", search.spanId())
                .addIf(!search.scopeName().isEmpty(), " AND scope_name = ?", search.scopeName())
                .addIf(!search.body().isEmpty(), " AND body = ?", search.body());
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
            case "service" -> where.add(" AND INSTR(LOWER(service_name), LOWER(?)) > 0", search.search());
            case "trace" -> where.addIf(search.traceId().isEmpty(), " AND trace_id = ?", search.search());
            default -> where.add(" AND INSTR(LOWER(body), LOWER(?)) > 0", search.search());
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
    private static Sql condition(String column, LogSearch.Attribute attribute) {
        String value = "json_extract(" + column + ", '$.\"' || ? || '\"')";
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
    public Page<LogRecord> search(LogSearch search, Page.Request page, SortOrder order) {
        Sql where = matching(search);
        long total;
        try (TracedSpan _ = Monitoring.startSpan("logs.count")) {
            total = Sql.of("SELECT COUNT(*) FROM log_records WHERE ").add(where).number();
        }
        if (total == 0) {
            return new Page<>(null, 0);
        }
        String direction = order.direction().equalsIgnoreCase("asc") ? "ASC" : "DESC";
        List<Stored> rows;
        try (TracedSpan _ = Monitoring.startSpan("logs.fetch")) {
            rows = Sql.of("SELECT " + COLUMNS + " FROM log_records WHERE ").add(where)
                    .add(" ORDER BY " + order.column(SORTABLE, "timestamp") + " " + direction + ", id LIMIT ? OFFSET ?", page.size(),
                            page.offset()).list(SqliteLogReads::stored);
        }
        try (TracedSpan _ = Monitoring.startSpan("logs.decode_rows")) {
            return new Page<>(rows.stream().map(Stored::decoded).toList(), total);
        }
    }

    @Override
    public List<LogHistogram.Counted> histogram(LogSearch search, long stepSeconds) {
        return Sql.of("SELECT " + SqliteCharts.bucket("timestamp", stepSeconds) + " AS bucket, " + LogHistogram.LEVEL
                + " AS level, COUNT(*) AS count FROM log_records WHERE ").add(matching(search)).add(" GROUP BY bucket, level")
                .list(row -> new LogHistogram.Counted(row.number("bucket"), row.integer("level"), row.number("count")));
    }

    private static Sql values(LogSearch.Charted charted, long stepSeconds) {
        return Sql.of("SELECT bucket, " + SqliteCharts.NUMBER + " AS v FROM (SELECT "
                + SqliteCharts.bucket("timestamp", stepSeconds) + " AS bucket, json_extract(" + column(charted.scope())
                + ", '$.\"' || ? || '\"') AS raw FROM log_records WHERE ", charted.key()).add(matching(charted.search()))
                .add(") WHERE raw IS NOT NULL");
    }

    @Override
    public List<ChartStats> chartStats(LogSearch.Charted charted, long stepSeconds) {
        return SqliteCharts.stats(values(charted, stepSeconds));
    }

    @Override
    public List<ChartBinning.Counted> chartBins(LogSearch.Charted charted, ChartBinning binning) {
        return SqliteCharts.bins(values(charted, 0), binning);
    }

    /**
     * Names the index: without statistics the planner prefers the one on project and time, which also serves the order but
     * reads every log of the project in the window.
     */
    @Override
    public List<LogRecord> ofSession(Breadcrumbs query) {
        return query.chronological(Sql.of("SELECT " + COLUMNS + """
                 FROM log_records INDEXED BY idx_log_records_session
                WHERE project_id = ? AND json_extract(log_attributes, '$."session.id"') = ? AND timestamp >= ? AND timestamp <= ?
                    AND COALESCE(json_extract(log_attributes, '$."event.name"'), '') NOT IN\s""",
                query.projectId(), query.sessionId(), query.from(), query.to()).addIn(Breadcrumbs.SKIPPED_EVENTS)
                .add(" ORDER BY timestamp " + query.direction() + " LIMIT ?", query.limit()).list(SqliteLogReads::record));
    }

    @Override
    public VisitorPaths visitorPaths(VisitorPaths.Query query) {
        String from = SqlTimes.fixedNano(query.from());
        return Sql.of("SELECT session_id, event_name, route, timestamp < ? AS before, "
                + (query.needsAttributes() ? "COALESCE(log_attributes, '')" : "''") + " AS attributes", from).add("""
                 FROM (
                    SELECT id, timestamp, json_extract(log_attributes, '$."session.id"') AS session_id,
                        COALESCE(json_extract(log_attributes, '$."event.name"'), '') AS event_name, log_attributes,
                        COALESCE(json_extract(log_attributes, '$."http.route"'), '') AS route
                    FROM log_records
                    WHERE project_id = ? AND timestamp >= ? AND timestamp < ?
                ) AS events
                WHERE session_id <> '' AND ((event_name = 'page_view' AND trim(route) <> '')
                    OR event_name IN ('session.start', 'session.end')""",
                query.projectId(), query.from().minus(SessionEnd.MAX_SPAN), query.to()).add(query.filterRows())
                .add(") ORDER BY timestamp, event_name = 'session.end', id LIMIT ?", VisitorPaths.READ_LIMIT + 1)
                .read(rows -> {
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
