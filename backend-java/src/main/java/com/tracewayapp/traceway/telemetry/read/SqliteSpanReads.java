package com.tracewayapp.traceway.telemetry.read;

import com.tracewayapp.traceway.db.Database;
import com.tracewayapp.traceway.telemetry.store.SpanTimes;
import java.nio.charset.StandardCharsets;
import java.sql.SQLException;
import java.time.Instant;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

public final class SqliteSpanReads implements SpanReads {
    private static final String TOPOLOGY = "project_id, trace_id, span_id, parent_span_id, name, duration, span_kind, status_code,"
            + " service_name, scope_name, start_time_unix_nano, recorded_at";
    private static final String START = "CAST(start_time_unix_nano AS INTEGER)";
    private static final String WINNER = "duration DESC, otlp DESC";

    private static final String STATEMENT = "substr(coalesce(json_extract(span_attributes, '$.\"db.query.text\"'),"
            + " json_extract(span_attributes, '$.\"db.statement\"'), ''), 1, 240) AS db_statement";
    private static final String HTTP_STATUS = "substr(coalesce(nullif(json_extract(span_attributes,"
            + " '$.\"http.response.status_code\"'), ''), json_extract(span_attributes, '$.\"http.status_code\"'), ''), 1, 8)"
            + " AS http_status";
    /**
     * Which spans survive the row cap on a whole trace: errors, then entry points, then the slowest. A parent usually
     * outlasts its children, so the duration also tends to keep the path above a span.
     */
    private static final String IMPORTANCE = " ORDER BY (status_code = 2) DESC, (parent_span_id = '' OR span_kind IN (2, 5)) DESC,"
            + " duration DESC, span_id";

    /** The value of an attribute, with the key as its placeholder; NULL when the span lacks it. */
    private static final String ATTRIBUTE = "json_extract(span_attributes, '$.\"' || ? || '\"')";

    private static final Map<String, String> ORDERS = Map.of(
            "start_time desc", START + " DESC, span_id DESC",
            "start_time asc", START + " ASC, span_id ASC",
            "duration desc", "duration DESC, " + START + " DESC",
            "duration asc", "duration ASC, " + START + " DESC");

    /**
     * One version of every span the condition selects. It must be chosen before anything is filtered or limited, or the
     * topology, the attributes and the export of a span could describe different retries.
     */
    private static Sql winners(String columns, Sql where) {
        return Sql.of("(SELECT " + columns + " FROM (SELECT " + columns + ", ROW_NUMBER() OVER (PARTITION BY project_id, trace_id,"
                + " span_id ORDER BY " + WINNER + ") AS version FROM spans_v2 WHERE ").add(where).add(") ranked WHERE version = 1) winners");
    }

    private static Sql traces(List<SpanLookup> lookups) {
        Sql where = Sql.of("(");
        for (int i = 0; i < lookups.size(); i++) {
            where.add((i == 0 ? "" : " OR ") + "(project_id = ? AND trace_id = ?)", lookups.get(i).projectId(),
                    lookups.get(i).traceId());
        }
        return where.add(")").add(SpanLookup.window(lookups));
    }

    private static Span span(Row row, String statement, String httpStatus) throws SQLException {
        return new Span(row.uuid("project_id"), row.text("trace_id"), row.text("span_id"), row.text("parent_span_id"),
                row.text("name"), start(row), row.number("duration"), row.time("recorded_at"), row.integer("span_kind"),
                row.integer("status_code"), row.text("service_name"), row.text("scope_name"), null, false, statement, httpStatus);
    }

    private static Instant start(Row row) throws SQLException {
        return SpanTimes.toInstant(Long.parseUnsignedLong(row.text("start_time_unix_nano")));
    }

    @Override
    public List<Span> topology(List<SpanLookup> lookups, long fromNanos) {
        return Sql.of("SELECT " + TOPOLOGY + " FROM ").add(winners(TOPOLOGY, traces(lookups)))
                .addIf(fromNanos > 0, " WHERE " + START + " >= ?", fromNanos)
                .add(" ORDER BY " + START + ", span_id LIMIT ?", SpanGraphs.MAX_ROWS + 1).list(row -> span(row, "", ""));
    }

    @Override
    public List<Span> outline(List<SpanLookup> lookups) {
        return Sql.of("SELECT " + TOPOLOGY + ", " + STATEMENT + ", " + HTTP_STATUS + " FROM ")
                .add(winners(TOPOLOGY + ", span_attributes", traces(lookups))).add(IMPORTANCE + " LIMIT ?", SpanGraphs.MAX_ROWS + 1)
                .list(row -> span(row, row.text("db_statement"), row.text("http_status")));
    }

    @Override
    public Map<String, SpanAttributes> attributes(SpanLookup lookup, Collection<String> spanIds, long budget) {
        int perSpan = SpanGraphs.MAX_SPAN_BYTES;
        Sql where = Sql.of("project_id = ? AND trace_id = ? AND span_id IN ", lookup.projectId(), lookup.traceId()).addIn(spanIds)
                .add(SpanLookup.window(List.of(lookup)));
        return Sql.of("""
                SELECT span_id, CASE WHEN size > ? OR running > ? THEN '' ELSE attributes END AS attributes,
                    CASE WHEN size > ? THEN ? WHEN running > ? THEN ? END AS omitted
                FROM (SELECT span_id, attributes, size, start_order,
                    SUM(CASE WHEN size > ? THEN 0 ELSE size END) OVER (ORDER BY start_order, span_id
                        ROWS BETWEEN UNBOUNDED PRECEDING AND CURRENT ROW) AS running
                    FROM (SELECT span_id, span_attributes AS attributes, length(CAST(span_attributes AS BLOB)) AS size,\s""",
                perSpan, budget, perSpan, GraphStatus.ATTRIBUTE_SIZE, budget, GraphStatus.ATTRIBUTE_BUDGET, perSpan)
                .add(START + " AS start_order FROM ")
                .add(winners("project_id, trace_id, span_id, span_attributes, start_time_unix_nano", where))
                .add(") sized) budgeted").read(rows -> {
                    Row row = new Row(rows);
                    Map<String, SpanAttributes> attributes = new HashMap<>();
                    while (rows.next()) {
                        String text = row.text("attributes");
                        attributes.put(row.text("span_id"), new SpanAttributes(Database.stringMap(text), row.textOrNull("omitted"),
                                text.getBytes(StandardCharsets.UTF_8).length));
                    }
                    return attributes;
                });
    }

    @Override
    public Optional<byte[]> otlp(UUID projectId, String traceId, String spanId, Instant at) {
        return Optional.ofNullable(Sql.of("SELECT otlp FROM spans_v2 WHERE project_id = ? AND trace_id = ? AND span_id = ?",
                projectId, traceId, spanId).add(Window.around(at, Window.TRACE)).add(" ORDER BY " + WINNER + " LIMIT 1")
                .first(row -> row.bytes("otlp")));
    }

    private static Sql matching(SpanSearch search) {
        Sql scope = new Window(search.projectId(), search.from(), search.to()).where()
                .addIf(!search.traceId().isEmpty(), " AND trace_id = ?", search.traceId());
        Sql matching = winners("*", scope).add(" WHERE 1 = 1")
                .addIf(!search.service().isEmpty(), " AND service_name = ?", search.service())
                .addIf(!search.name().isEmpty(), " AND INSTR(LOWER(name), LOWER(?)) > 0", search.name())
                .addIf(search.kind() != null, " AND span_kind = ?", search.kind())
                .addIf(search.status() != null, " AND status_code = ?", search.status())
                .addIf(search.minDuration() > 0, " AND duration >= ?", search.minDuration())
                .addIf(search.maxDuration() > 0, " AND duration <= ?", search.maxDuration());
        search.attributes().forEach(attribute -> matching.add(" AND ").add(condition(attribute)));
        return matching;
    }

    /** COALESCE keeps the negated conditions true for a span without the attribute, where the value is NULL. */
    private static Sql condition(SpanSearch.Attribute attribute) {
        if (attribute.exists()) {
            return Sql.of(ATTRIBUTE + (attribute.exclude() ? " IS NULL" : " IS NOT NULL"), attribute.key());
        }
        if (attribute.contains()) {
            return Sql.of("INSTR(LOWER(COALESCE(" + ATTRIBUTE + ", '')), LOWER(?))" + (attribute.exclude() ? " = 0" : " > 0"),
                    attribute.key(), attribute.value());
        }
        return attribute.exclude() ? Sql.of("COALESCE(" + ATTRIBUTE + ", '') != ?", attribute.key(), attribute.value())
                : Sql.of(ATTRIBUTE + " = ?", attribute.key(), attribute.value());
    }

    @Override
    public Page<Span> search(SpanSearch search, String orderBy, Page.Request page) {
        Sql matching = matching(search);
        long total = Sql.of("SELECT COUNT(*) FROM ").add(matching).number();
        return new Page<>(Sql.of("SELECT " + TOPOLOGY + " FROM ").add(matching)
                .add(" ORDER BY " + ORDERS.getOrDefault(orderBy, ORDERS.get("start_time desc")) + ", trace_id, span_id LIMIT ? OFFSET ?",
                        page.size(), page.offset()).list(row -> span(row, "", "")), total);
    }

    @Override
    public List<String> services(Window window) {
        return Sql.of("SELECT service_name FROM spans_v2 WHERE ").add(window.where())
                .add(" AND service_name != '' GROUP BY service_name ORDER BY COUNT(*) DESC LIMIT 100")
                .list(row -> row.text("service_name"));
    }

    private static Sql values(Charted charted, long stepSeconds) {
        String bucket = SqliteCharts.bucket("recorded_at", stepSeconds) + " AS bucket";
        if (charted.attribute().isEmpty()) {
            return Sql.of("SELECT " + bucket + ", duration / 1e6 AS v FROM ").add(matching(charted.search()));
        }
        return Sql.of("SELECT bucket, " + SqliteCharts.NUMBER + " AS v FROM (SELECT " + bucket + ", " + ATTRIBUTE + " AS raw FROM ",
                charted.attribute()).add(matching(charted.search())).add(") WHERE raw IS NOT NULL");
    }

    @Override
    public List<ChartStats> chartStats(Charted charted, long stepSeconds) {
        return SqliteCharts.stats(values(charted, stepSeconds));
    }

    @Override
    public List<ChartBinning.Counted> chartBins(Charted charted, ChartBinning binning) {
        return SqliteCharts.bins(values(charted, 0), binning);
    }

    @Override
    public List<SessionRequest> sessionRequests(Breadcrumbs query) {
        return query.chronological(Sql.of("""
                SELECT trace_id, span_id, name, start_time_unix_nano, duration, status_code,
                    COALESCE(json_extract(span_attributes, '$."http.request.method"'), '') AS method,
                    COALESCE(json_extract(span_attributes, '$."url.full"'), '') AS url,
                    COALESCE(json_extract(span_attributes, '$."http.response.status_code"'), '') AS http_status,
                    COALESCE(json_extract(span_attributes, '$."error.type"'), '') AS error_type
                FROM spans_v2
                WHERE project_id = ? AND json_extract(span_attributes, '$."session.id"') = ?
                    AND recorded_at >= ? AND recorded_at <= ? AND span_kind = 3
                ORDER BY CAST(start_time_unix_nano AS INTEGER)\s""" + query.direction() + " LIMIT ?",
                query.projectId(), query.sessionId(), query.from(), query.to(), query.limit())
                .list(row -> new SessionRequest(row.text("trace_id"), row.text("span_id"), row.text("name"), start(row),
                        row.number("duration"), row.integer("status_code"), row.text("method"), row.text("url"),
                        row.text("http_status"), row.text("error_type"))));
    }
}
