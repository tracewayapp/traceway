package com.tracewayapp.traceway.repositories.telemetry.clickhouse;

import com.tracewayapp.traceway.config.ClickHouseStorage;
import com.tracewayapp.traceway.db.ClickHouse;
import com.tracewayapp.traceway.db.Database;
import com.tracewayapp.traceway.db.clickhouse.ResultRows;
import com.tracewayapp.traceway.models.telemetry.ChartStats;
import com.tracewayapp.traceway.models.telemetry.GraphStatus;
import com.tracewayapp.traceway.models.telemetry.Page;
import com.tracewayapp.traceway.models.telemetry.SessionRequest;
import com.tracewayapp.traceway.models.telemetry.Span;
import com.tracewayapp.traceway.models.telemetry.search.FilterSuggestion;
import com.tracewayapp.traceway.models.telemetry.search.SpanSearch;
import com.tracewayapp.traceway.models.telemetry.search.Window;
import com.tracewayapp.traceway.repositories.telemetry.Breadcrumbs;
import com.tracewayapp.traceway.repositories.telemetry.ChartBinning;
import com.tracewayapp.traceway.repositories.telemetry.FieldConditions;
import com.tracewayapp.traceway.repositories.telemetry.SpanAttributes;
import com.tracewayapp.traceway.repositories.telemetry.SpanContext;
import com.tracewayapp.traceway.repositories.telemetry.SpanGraphs;
import com.tracewayapp.traceway.repositories.telemetry.SpanLookup;
import com.tracewayapp.traceway.repositories.telemetry.SpanReads;
import com.tracewayapp.traceway.repositories.telemetry.SpanTimes;
import com.tracewayapp.traceway.repositories.telemetry.Sql;
import com.tracewayapp.traceway.repositories.telemetry.SuggestionSource;
import com.tracewayapp.traceway.repositories.telemetry.TelemetryReadException;
import java.time.Instant;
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
public class ClickHouseSpanReads implements SpanReads {
    private static final String TOPOLOGY = "project_id, trace_id, span_id, parent_span_id, name, duration, span_kind, status_code,"
            + " service_name, scope_name, start_time_unix_nano, recorded_at";
    /** A stored digest of the span settles between equal durations, so that no read has to compare payloads. */
    private static final String WINNER = "duration DESC, span_version DESC";

    static final String TRACE_SETTINGS = " SETTINGS max_execution_time=10, max_rows_to_read=1000000,"
            + " max_bytes_to_read=268435456, max_memory_usage=268435456, read_overflow_mode='throw', timeout_overflow_mode='throw'";
    /** A search reads every span of the project in its range, so time and memory hold it rather than a number of rows. */
    static final String SEARCH_SETTINGS =
            " SETTINGS max_execution_time=15, timeout_overflow_mode='throw', max_memory_usage=1073741824";
    /** TOO_MANY_ROWS, TIMEOUT_EXCEEDED, TOO_SLOW, MEMORY_LIMIT_EXCEEDED, TOO_MANY_BYTES, TOO_MANY_ROWS_OR_BYTES. */
    private static final Set<Integer> READ_LIMITS = Set.of(158, 159, 160, 241, 307, 396);

    private static final String STATEMENT = "substringUTF8(if(span_attributes['db.query.text'] != '',"
            + " span_attributes['db.query.text'], span_attributes['db.statement']), 1, 240) AS db_statement";
    private static final String HTTP_STATUS = "substringUTF8(if(span_attributes['http.response.status_code'] != '',"
            + " span_attributes['http.response.status_code'], span_attributes['http.status_code']), 1, 8) AS http_status";
    /**
     * Which spans survive the row cap on a whole trace: errors, then entry points, then the slowest. A parent usually
     * outlasts its children, so the duration also tends to keep the path above a span.
     */
    private static final String IMPORTANCE = " ORDER BY (status_code = 2) DESC, (parent_span_id = '' OR span_kind IN (2, 5)) DESC,"
            + " duration DESC, span_id";

    private static final Map<String, String> ORDERS = Map.of(
            "start_time desc", "start_time_unix_nano DESC, span_id DESC",
            "start_time asc", "start_time_unix_nano ASC, span_id ASC",
            "duration desc", "duration DESC, start_time_unix_nano DESC",
            "duration asc", "duration ASC, start_time_unix_nano DESC");

    private final ClickHouseSql clickHouseSql;
    private final ClickHouseCharts clickHouseCharts;
    private final ClickHouseSuggestions clickHouseSuggestions;

    ClickHouseSpanReads(ClickHouseSql clickHouseSql, ClickHouseCharts clickHouseCharts,
            ClickHouseSuggestions clickHouseSuggestions) {
        this.clickHouseSql = clickHouseSql;
        this.clickHouseCharts = clickHouseCharts;
        this.clickHouseSuggestions = clickHouseSuggestions;
    }

    /**
     * One version of every span the condition selects. It must be chosen before anything is filtered or limited, or the
     * topology, the attributes and the export of a span could describe different retries.
     */
    private static Sql winners(String columns, Sql where) {
        return Sql.of("(SELECT " + columns + " FROM (SELECT " + columns + ", ROW_NUMBER() OVER (PARTITION BY project_id, trace_id,"
                + " span_id ORDER BY " + WINNER + ") AS version FROM spans_v2 WHERE ").add(where).add(") ranked WHERE version = 1) winners");
    }

    /**
     * One lookup compares with {@code =}, so that the index is searched by project and trace. Several name both sets of keys
     * for the same reason, and the pairs keep a project from matching another one's trace.
     */
    private static Sql traces(List<SpanLookup> lookups) {
        if (lookups.size() == 1) {
            return Sql.of("project_id = ? AND trace_id = ?", lookups.getFirst().projectId(), lookups.getFirst().traceId())
                    .add(SpanLookup.window(lookups));
        }
        Sql where = Sql.of("project_id IN (?) AND trace_id IN (?) AND (project_id, trace_id) IN (",
                lookups.stream().map(SpanLookup::projectId).distinct().toList(),
                lookups.stream().map(SpanLookup::traceId).distinct().toList());
        for (int i = 0; i < lookups.size(); i++) {
            where.add(i == 0 ? "(?, ?)" : ", (?, ?)", lookups.get(i).projectId(), lookups.get(i).traceId());
        }
        return where.add(")").add(SpanLookup.window(lookups));
    }

    private static Span span(ResultRows row, String statement, String httpStatus) {
        return new Span(row.uuid("project_id"), row.text("trace_id"), row.text("span_id"), row.text("parent_span_id"),
                row.text("name"), start(row), row.number("duration"), row.time("recorded_at"), row.integer("span_kind"),
                row.integer("status_code"), row.text("service_name"), row.text("scope_name"), null, false, statement, httpStatus);
    }

    private static Instant start(ResultRows row) {
        return SpanTimes.toInstant(row.number("start_time_unix_nano"));
    }

    @Override
    public List<Span> topology(List<SpanLookup> lookups, long fromNanos) {
        return lookups.isEmpty() ? List.of() : clickHouseSql.list(Sql.of("SELECT " + TOPOLOGY + " FROM ")
                .add(winners(TOPOLOGY, traces(lookups)))
                .addIf(fromNanos > 0, " WHERE start_time_unix_nano >= ?", fromNanos)
                .add(" ORDER BY start_time_unix_nano ASC, span_id ASC LIMIT ?" + TRACE_SETTINGS, SpanGraphs.MAX_ROWS + 1),
                row -> span(row, "", ""));
    }

    @Override
    public List<Span> outline(List<SpanLookup> lookups) {
        return clickHouseSql.list(Sql.of("SELECT " + TOPOLOGY + ", " + STATEMENT + ", " + HTTP_STATUS + " FROM ")
                .add(winners(TOPOLOGY + ", span_attributes", traces(lookups)))
                .add(IMPORTANCE + " LIMIT ?" + TRACE_SETTINGS, SpanGraphs.MAX_ROWS + 1),
                row -> span(row, row.text("db_statement"), row.text("http_status")));
    }

    @Override
    public Map<String, SpanAttributes> attributes(SpanLookup lookup, Collection<String> spanIds, long budget) {
        int perSpan = SpanGraphs.MAX_SPAN_BYTES;
        Sql where = Sql.of("project_id = ? AND trace_id = ? AND span_id IN (?)", lookup.projectId(), lookup.traceId(), spanIds)
                .add(SpanLookup.window(List.of(lookup)));
        return clickHouseSql.read(Sql.of("""
                SELECT span_id, CASE WHEN size > ? OR running > ? THEN '' ELSE attributes END AS stored,
                    CASE WHEN size > ? THEN ? WHEN running > ? THEN ? ELSE '' END AS omitted
                FROM (SELECT span_id, attributes, size, start_order,
                    SUM(CASE WHEN size > ? THEN 0 ELSE size END) OVER (ORDER BY start_order, span_id
                        ROWS BETWEEN UNBOUNDED PRECEDING AND CURRENT ROW) AS running
                    FROM (SELECT span_id, toJSONString(span_attributes) AS attributes, length(toJSONString(span_attributes)) AS size,
                        start_time_unix_nano AS start_order FROM\s""",
                perSpan, budget, perSpan, GraphStatus.ATTRIBUTE_SIZE, budget, GraphStatus.ATTRIBUTE_BUDGET, perSpan)
                .add(winners("project_id, trace_id, span_id, span_attributes, start_time_unix_nano", where))
                .add(") sized) budgeted ORDER BY start_order, span_id" + TRACE_SETTINGS), rows -> {
                    Map<String, SpanAttributes> attributes = new HashMap<>();
                    while (rows.next()) {
                        String omitted = rows.text("omitted");
                        attributes.putIfAbsent(rows.text("span_id"), new SpanAttributes(Database.stringMap(rows.text("stored")),
                                omitted.isEmpty() ? null : omitted, rows.bytes("stored").length));
                    }
                    return attributes;
                });
    }

    @Override
    public boolean isReadLimit(TelemetryReadException failure) {
        return failure.getCause() instanceof ClickHouse.ClickHouseException refused && refused.code() != null
                && READ_LIMITS.contains(refused.code());
    }

    @Override
    public Optional<byte[]> otlp(UUID projectId, String traceId, String spanId, Instant at) {
        return Optional.ofNullable(clickHouseSql.first(Sql.of("SELECT resource_pb, scope_pb, span_pb FROM spans_v2"
                + " WHERE project_id = ? AND trace_id = ? AND span_id = ?", projectId, traceId, spanId)
                .add(Sql.around(at, Window.TRACE)).add(" ORDER BY " + WINNER + " LIMIT 1" + TRACE_SETTINGS),
                row -> SpanContext.payload(row.bytes("resource_pb"), row.bytes("scope_pb"), row.bytes("span_pb"))));
    }

    private static Sql scope(SpanSearch search) {
        return Sql.within(new Window(search.projectId(), search.from(), search.to()))
                .addIf(!search.traceId().isEmpty(), " AND trace_id = ?", search.traceId());
    }

    private static Sql matching(SpanSearch search) {
        Sql matching = scope(search)
                .addIf(!search.name().isEmpty(), " AND positionCaseInsensitive(name, ?) > 0", search.name())
                .addIf(search.minDuration() > 0, " AND duration >= ?", search.minDuration())
                .addIf(search.maxDuration() > 0, " AND duration <= ?", search.maxDuration());
        search.fields().forEach(condition -> matching.add(" AND ")
                .add(FieldConditions.of(condition, "positionCaseInsensitive(" + condition.field().column() + ", ?) > 0")));
        search.attributes().forEach(attribute -> matching.add(" AND ").add(condition(attribute)));
        return matching;
    }

    /** A map answers '' for a key it lacks, so the negated conditions keep the spans without the attribute. */
    private static Sql condition(SpanSearch.Attribute attribute) {
        if (attribute.exists()) {
            return Sql.of((attribute.exclude() ? "NOT " : "") + "mapContains(span_attributes, ?)", attribute.key());
        }
        if (attribute.contains()) {
            return Sql.of("positionCaseInsensitive(span_attributes[?], ?) " + (attribute.exclude() ? "= 0" : "> 0"),
                    attribute.key(), attribute.value());
        }
        return Sql.of("span_attributes[?] " + (attribute.exclude() ? "!=" : "=") + " ?", attribute.key(), attribute.value());
    }

    /**
     * The winning version of every span the search matches, as something to select {@code project_id, trace_id, span_id,
     * duration} and the column {@code extra} from, and {@code chart_raw} when {@code value} is given.
     *
     * <p>Choosing the winner of every span in the range takes a sort, and memory in proportion to all of them, although only a
     * retried export stores a span twice. So the spans stored more than once are found first, by a hash of their identity. The
     * others have one version, which is filtered as it is read, and only the few go through the sort. Spans whose hashes
     * collide merely take the longer way, so the answer stays exact.
     *
     * <p>In the sort the verdict of the filters and the value close the order, which makes ClickHouse compute them before it
     * instead of carrying the attributes through it. {@code PREWHERE} is spelled out because ClickHouse would otherwise hash
     * every span of the range before a selective filter removed any.
     */
    private static Sql spans(SpanSearch search, String extra, Sql value) {
        Sql scope = scope(search);
        Sql matching = matching(search);
        String columns = "project_id, trace_id, span_id, duration, " + extra;
        Sql selected = Sql.of(columns);
        String order = WINNER + ", span_match";
        if (value != null) {
            selected.add(", ").add(value).add(" AS chart_raw");
            columns += ", chart_raw";
            order += ", chart_raw";
        }
        Sql repeated = Sql.of("(SELECT cityHash64(trace_id, span_id) FROM spans_v2 WHERE ").add(scope)
                .add(" GROUP BY cityHash64(trace_id, span_id) HAVING count() > 1)");
        return Sql.of("(SELECT ").add(selected).add(" FROM spans_v2 PREWHERE ").add(matching)
                .add(" WHERE cityHash64(trace_id, span_id) NOT IN ").add(repeated)
                .add(" UNION ALL SELECT " + columns + " FROM (SELECT *, ROW_NUMBER() OVER (PARTITION BY project_id, trace_id, span_id"
                        + " ORDER BY " + order + ") AS version FROM (SELECT ").add(selected).add(", span_version, toUInt8(")
                .add(matching).add(") AS span_match FROM spans_v2 PREWHERE ").add(scope)
                .add(" WHERE cityHash64(trace_id, span_id) IN ").add(repeated)
                .add(") versions) ranked WHERE version = 1 AND span_match) spans");
    }

    /** Good and total spans per slice, for the SLOs over spans. */
    static Sql sliCounts(SpanSearch search, Sql good, int bucketMinutes) {
        return Sql.of("SELECT " + ClickHouseConditions.epochBucket("recorded_at", bucketMinutes * 60L)
                + " AS bucket, count() AS total, countIf(").add(good).add(") AS good FROM ")
                .add(winners("recorded_at, duration, status_code", matching(search)))
                .add(" GROUP BY bucket ORDER BY bucket ASC" + SEARCH_SETTINGS);
    }

    /** The spans of the page are chosen by what their order reads; the rest of their columns is read for those alone. */
    @Override
    public Page<Span> search(SpanSearch search, String orderBy, Page.Request page) {
        String order = " ORDER BY " + ORDERS.getOrDefault(orderBy, ORDERS.get("start_time desc")) + ", trace_id, span_id";
        Sql matching = spans(search, "start_time_unix_nano", null);
        long total = clickHouseSql.number(Sql.of("SELECT count() FROM ").add(matching).add(SEARCH_SETTINGS));
        Sql chosen = scope(search).add(" AND (trace_id, span_id) IN (SELECT trace_id, span_id FROM ").add(matching)
                .add(order + " LIMIT ? OFFSET ?)", page.size(), page.offset());
        return new Page<>(clickHouseSql.list(Sql.of("SELECT " + TOPOLOGY + " FROM ").add(winners(TOPOLOGY, chosen))
                .add(order + SEARCH_SETTINGS), row -> span(row, "", "")), total);
    }

    @Override
    public List<String> suggest(SpanSearch search, FilterSuggestion wanted) {
        return clickHouseSuggestions.read(wanted, SuggestionSource.SPANS, spans(search, "service_name, span_attributes", null));
    }

    @Override
    public List<String> services(Window window) {
        return clickHouseSql.list(Sql.of("SELECT service_name FROM spans_v2 WHERE ").add(Sql.within(window))
                .add(" AND service_name != '' GROUP BY service_name ORDER BY count() DESC LIMIT 100" + SEARCH_SETTINGS),
                row -> row.text("service_name"));
    }

    private static Sql values(Charted charted, long stepSeconds) {
        String bucket = ClickHouseCharts.bucket("recorded_at", stepSeconds) + " AS bucket";
        String key = charted.attribute();
        if (key.isEmpty()) {
            return Sql.of("SELECT " + bucket + ", toUInt8(1) AS num, duration / 1e6 AS v FROM ")
                    .add(spans(charted.search(), "recorded_at", null));
        }
        return Sql.of("SELECT bucket, " + ClickHouseCharts.NUMBER + " FROM (SELECT " + bucket + ", chart_raw AS raw FROM ")
                .add(spans(charted.search().carrying(key), "recorded_at", Sql.of("span_attributes[?]", key))).add(")");
    }

    @Override
    public List<ChartStats> chartStats(Charted charted, long stepSeconds) {
        return clickHouseCharts.stats(values(charted, stepSeconds), SEARCH_SETTINGS);
    }

    @Override
    public List<ChartBinning.Counted> chartBins(Charted charted, ChartBinning binning) {
        return clickHouseCharts.bins(values(charted, 0), binning, SEARCH_SETTINGS);
    }

    @Override
    public List<SessionRequest> sessionRequests(Breadcrumbs query) {
        return query.chronological(clickHouseSql.list(Sql.of("""
                SELECT trace_id, span_id, name, start_time_unix_nano, duration, status_code,
                    span_attributes['http.request.method'] AS method, span_attributes['url.full'] AS url,
                    span_attributes['http.response.status_code'] AS http_status, span_attributes['error.type'] AS error_type
                FROM spans_v2
                WHERE project_id = ? AND session_id = ? AND recorded_at >= ? AND recorded_at <= ? AND span_kind = 3
                ORDER BY start_time_unix_nano\s""" + query.direction() + " LIMIT ?",
                query.projectId(), query.sessionId(), query.from(), query.to(), query.limit()),
                row -> new SessionRequest(row.text("trace_id"), row.text("span_id"), row.text("name"), start(row),
                        row.number("duration"), row.integer("status_code"), row.text("method"), row.text("url"),
                        row.text("http_status"), row.text("error_type"))));
    }
}
