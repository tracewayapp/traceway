package com.tracewayapp.traceway.repositories.telemetry.embedded;

import com.tracewayapp.traceway.config.EmbeddedStorage;
import com.tracewayapp.traceway.db.Database;
import com.tracewayapp.traceway.models.telemetry.ChartStats;
import com.tracewayapp.traceway.models.telemetry.GraphStatus;
import com.tracewayapp.traceway.models.telemetry.Page;
import com.tracewayapp.traceway.models.telemetry.SessionRequest;
import com.tracewayapp.traceway.models.telemetry.Span;
import com.tracewayapp.traceway.models.telemetry.search.FieldCondition;
import com.tracewayapp.traceway.models.telemetry.search.FilterSuggestion;
import com.tracewayapp.traceway.models.telemetry.search.SpanField;
import com.tracewayapp.traceway.models.telemetry.search.SpanSearch;
import com.tracewayapp.traceway.models.telemetry.search.Window;
import com.tracewayapp.traceway.repositories.telemetry.Breadcrumbs;
import com.tracewayapp.traceway.repositories.telemetry.ChartBinning;
import com.tracewayapp.traceway.repositories.telemetry.FieldConditions;
import com.tracewayapp.traceway.repositories.telemetry.Row;
import com.tracewayapp.traceway.repositories.telemetry.SpanAttributes;
import com.tracewayapp.traceway.repositories.telemetry.SpanGraphs;
import com.tracewayapp.traceway.repositories.telemetry.SpanLookup;
import com.tracewayapp.traceway.repositories.telemetry.SpanReads;
import com.tracewayapp.traceway.repositories.telemetry.SpanTimes;
import com.tracewayapp.traceway.repositories.telemetry.Sql;
import com.tracewayapp.traceway.repositories.telemetry.SuggestionSource;
import java.nio.charset.StandardCharsets;
import java.sql.SQLException;
import java.time.Instant;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.springframework.stereotype.Repository;

@Repository
@EmbeddedStorage
public class EmbeddedSpanReads implements SpanReads {
    private static final String TOPOLOGY = "project_id, trace_id, span_id, parent_span_id, name, duration, span_kind, status_code,"
            + " service_name, scope_name, start_time_unix_nano, recorded_at";
    private static final String WINNER = "duration DESC, otlp DESC";

    /**
     * Which spans survive the row cap on a whole trace: errors, then entry points, then the slowest. A parent usually
     * outlasts its children, so the duration also tends to keep the path above a span.
     */
    private static final String IMPORTANCE = " ORDER BY (status_code = 2) DESC, (parent_span_id = '' OR span_kind IN (2, 5)) DESC,"
            + " duration DESC, span_id";


    private final EmbeddedSql embeddedSql;
    private final EmbeddedDialect dialect;
    private final String start;
    /** The value of an attribute, with the key as its placeholder; NULL when the span lacks it. */
    private final String attribute;
    private final Map<String, String> orders;

    public EmbeddedSpanReads(EmbeddedSql embeddedSql, EmbeddedDialect dialect) {
        this.embeddedSql = embeddedSql;
        this.dialect = dialect;
        start = dialect.spanStart();
        attribute = dialect.entry("span_attributes");
        orders = Map.of(
                "start_time desc", start + " DESC, span_id DESC",
                "start_time asc", start + " ASC, span_id ASC",
                "duration desc", "duration DESC, " + start + " DESC",
                "duration asc", "duration ASC, " + start + " DESC");
    }

    private String attribute(String key) {
        return dialect.entry("span_attributes", key);
    }

    /**
     * One version of every span the condition selects. It must be chosen before anything is filtered or limited, or the
     * topology, the attributes and the export of a span could describe different retries.
     */
    private static Sql winners(String columns, Sql where) {
        return Sql.of("(SELECT " + columns + " FROM (SELECT " + columns + ", ROW_NUMBER() OVER (PARTITION BY project_id, trace_id,"
                + " span_id ORDER BY " + WINNER + ") AS version FROM spans_v2 WHERE ").add(where).add(") ranked WHERE version = 1) winners");
    }

    private Sql traces(List<SpanLookup> lookups) {
        return dialect.inTraces(lookups).add(SpanLookup.window(lookups));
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
        return embeddedSql.list(Sql.of("SELECT " + TOPOLOGY + " FROM ").add(winners(TOPOLOGY, traces(lookups)))
                .addIf(fromNanos > 0, " WHERE " + start + " >= ?", fromNanos)
                .add(" ORDER BY " + start + ", span_id LIMIT ?", SpanGraphs.MAX_ROWS + 1), row -> span(row, "", ""));
    }

    @Override
    public List<Span> outline(List<SpanLookup> lookups) {
        String statement = "substr(coalesce(" + attribute("db.query.text") + ", " + attribute("db.statement") + ", ''), 1, 240)";
        String httpStatus = "substr(coalesce(nullif(" + attribute("http.response.status_code") + ", ''), "
                + attribute("http.status_code") + ", ''), 1, 8)";
        return embeddedSql.list(Sql.of("SELECT " + TOPOLOGY + ", " + statement + " AS db_statement, " + httpStatus + " AS http_status FROM ")
                .add(winners(TOPOLOGY + ", span_attributes", traces(lookups))).add(IMPORTANCE + " LIMIT ?",
                SpanGraphs.MAX_ROWS + 1), row -> span(row, row.text("db_statement"), row.text("http_status")));
    }

    @Override
    public Map<String, SpanAttributes> attributes(SpanLookup lookup, Collection<String> spanIds, long budget) {
        int perSpan = SpanGraphs.MAX_SPAN_BYTES;
        Sql where = dialect.inTrace(lookup.projectId(), lookup.traceId()).add(" AND span_id IN ").addIn(spanIds)
                .add(SpanLookup.window(List.of(lookup)));
        return embeddedSql.read(Sql.of("""
                SELECT span_id, CASE WHEN size > ? OR running > ? THEN '' ELSE attributes END AS attributes,
                    CASE WHEN size > ? THEN ? WHEN running > ? THEN ? END AS omitted
                FROM (SELECT span_id, attributes, size, start_order,
                    SUM(CASE WHEN size > ? THEN 0 ELSE size END) OVER (ORDER BY start_order, span_id
                        ROWS BETWEEN UNBOUNDED PRECEDING AND CURRENT ROW) AS running
                    FROM (SELECT span_id, span_attributes AS attributes,\s""",
                perSpan, budget, perSpan, GraphStatus.ATTRIBUTE_SIZE, budget, GraphStatus.ATTRIBUTE_BUDGET, perSpan)
                .add(dialect.byteLength("span_attributes") + " AS size, " + start + " AS start_order FROM ")
                .add(winners("project_id, trace_id, span_id, span_attributes, start_time_unix_nano", where))
                .add(") sized) budgeted"), rows -> {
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
        return Optional.ofNullable(embeddedSql.first(Sql.of("SELECT otlp FROM spans_v2 WHERE ")
                .add(dialect.inTrace(projectId, traceId))
                .add(" AND span_id = ?", spanId).add(Sql.around(at, Window.TRACE)).add(" ORDER BY " + WINNER + " LIMIT 1"),
                row -> row.bytes("otlp")));
    }

    /** The spans a search finds, as a table with their columns. */
    Sql matching(SpanSearch search) {
        Sql scope = Sql.within(new Window(search.projectId(), search.from(), search.to()));
        if (!search.traceId().isEmpty()) {
            scope.add(" AND ").add(dialect.inTrace(search.projectId(), search.traceId()));
        }
        Sql matching = winners("*", scope).add(" WHERE 1 = 1")
                .addIf(!search.name().isEmpty(), " AND " + dialect.textContains("name"), search.name())
                .addIf(search.minDuration() > 0, " AND duration >= ?", search.minDuration())
                .addIf(search.maxDuration() > 0, " AND duration <= ?", search.maxDuration());
        search.fields().forEach(condition -> matching.add(" AND ").add(condition(search.projectId(), condition)));
        search.attributes().forEach(attribute -> matching.add(" AND ").add(condition(attribute)));
        return matching;
    }

    private Sql condition(UUID projectId, FieldCondition<SpanField> condition) {
        return condition.field() == SpanField.TRACE
                ? FieldConditions.of(condition, dialect.inTrace(projectId, (String) condition.value()))
                : FieldConditions.of(condition, dialect.textContains(condition.field().column()));
    }

    /** COALESCE keeps the negated conditions true for a span without the attribute, where the value is NULL. */
    private Sql condition(SpanSearch.Attribute filter) {
        if (filter.exists()) {
            return Sql.of(attribute + (filter.exclude() ? " IS NULL" : " IS NOT NULL"), filter.key());
        }
        if (filter.contains()) {
            return Sql.of("INSTR(LOWER(COALESCE(" + attribute + ", '')), LOWER(?))" + (filter.exclude() ? " = 0" : " > 0"),
                    filter.key(), filter.value());
        }
        return filter.exclude() ? Sql.of("COALESCE(" + attribute + ", '') != ?", filter.key(), filter.value())
                : Sql.of(attribute + " = ?", filter.key(), filter.value());
    }

    @Override
    public Page<Span> search(SpanSearch search, String orderBy, Page.Request page) {
        Sql matching = matching(search);
        long total = embeddedSql.number(Sql.of("SELECT COUNT(*) FROM ").add(matching));
        return new Page<>(embeddedSql.list(Sql.of("SELECT " + TOPOLOGY + " FROM ").add(matching)
                .add(" ORDER BY " + orders.getOrDefault(orderBy, orders.get("start_time desc")) + ", trace_id, span_id LIMIT ? OFFSET ?",
                        page.size(), page.offset()), row -> span(row, "", "")), total);
    }

    @Override
    public List<String> suggest(SpanSearch search, FilterSuggestion wanted) {
        return embeddedSql.list(dialect.suggestions(wanted, SuggestionSource.SPANS, matching(search)), row -> row.text("candidate"));
    }

    @Override
    public List<String> services(Window window) {
        return embeddedSql.list(Sql.of("SELECT service_name FROM spans_v2 WHERE ").add(Sql.within(window))
                .add(" AND service_name != '' GROUP BY service_name ORDER BY COUNT(*) DESC LIMIT 100"), row -> row
                .text("service_name"));
    }

    private Sql values(Charted charted, long stepSeconds) {
        String bucket = dialect.bucket("recorded_at", stepSeconds) + " AS bucket";
        if (charted.attribute().isEmpty()) {
            return Sql.of("SELECT " + bucket + ", duration / 1e6 AS v FROM ").add(matching(charted.search()));
        }
        return Sql.of("SELECT bucket, " + dialect.chartNumber() + " AS v FROM (SELECT " + bucket + ", " + attribute + " AS raw FROM ",
                charted.attribute()).add(matching(charted.search())).add(") AS attr WHERE raw IS NOT NULL");
    }

    @Override
    public List<ChartStats> chartStats(Charted charted, long stepSeconds) {
        return dialect.chartStats(values(charted, stepSeconds));
    }

    @Override
    public List<ChartBinning.Counted> chartBins(Charted charted, ChartBinning binning) {
        return dialect.chartBins(values(charted, 0), binning);
    }

    @Override
    public List<SessionRequest> sessionRequests(Breadcrumbs query) {
        return query.chronological(embeddedSql.list(Sql.of("SELECT trace_id, span_id, name, start_time_unix_nano, duration, status_code, COALESCE("
                + attribute("http.request.method") + ", '') AS method, COALESCE(" + attribute("url.full") + ", '') AS url, COALESCE("
                + attribute("http.response.status_code") + ", '') AS http_status, COALESCE(" + attribute("error.type")
                + ", '') AS error_type FROM spans_v2 WHERE project_id = ? AND " + attribute("session.id") + " = ?"
                + " AND recorded_at >= ? AND recorded_at <= ? AND span_kind = 3 ORDER BY " + start + " " + query.direction()
                + " LIMIT ?",
                query.projectId(), query.sessionId(), query.from(), query.to(), query.limit()),
                row -> new SessionRequest(row.text("trace_id"), row.text("span_id"), row.text("name"), start(row),
                        row.number("duration"), row.integer("status_code"), row.text("method"), row.text("url"),
                        row.text("http_status"), row.text("error_type"))));
    }
}
