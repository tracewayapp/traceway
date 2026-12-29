package com.tracewayapp.traceway.repositories.telemetry.clickhouse;

import com.tracewayapp.traceway.config.ClickHouseStorage;
import com.tracewayapp.traceway.db.clickhouse.ResultRows;
import com.tracewayapp.traceway.models.telemetry.ChartStats;
import com.tracewayapp.traceway.models.telemetry.ListedLog;
import com.tracewayapp.traceway.models.telemetry.LogRecord;
import com.tracewayapp.traceway.models.telemetry.Page;
import com.tracewayapp.traceway.models.telemetry.VisitorPaths;
import com.tracewayapp.traceway.models.telemetry.search.FilterSuggestion;
import com.tracewayapp.traceway.models.telemetry.search.LogSearch;
import com.tracewayapp.traceway.models.telemetry.search.SortOrder;
import com.tracewayapp.traceway.monitoring.Monitoring;
import com.tracewayapp.traceway.monitoring.TracedSpan;
import com.tracewayapp.traceway.repositories.telemetry.Breadcrumbs;
import com.tracewayapp.traceway.repositories.telemetry.ChartBinning;
import com.tracewayapp.traceway.repositories.telemetry.FieldConditions;
import com.tracewayapp.traceway.repositories.telemetry.LogHistogram;
import com.tracewayapp.traceway.repositories.telemetry.LogReads;
import com.tracewayapp.traceway.repositories.telemetry.SessionEnd;
import com.tracewayapp.traceway.repositories.telemetry.Sql;
import com.tracewayapp.traceway.repositories.telemetry.SuggestionSource;
import com.tracewayapp.traceway.repositories.telemetry.VisitorPathQuery;
import com.tracewayapp.traceway.repositories.telemetry.VisitorPathReader;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;
import org.springframework.stereotype.Repository;

@Repository
@ClickHouseStorage
public class ClickHouseLogReads implements LogReads {
    private static final String COLUMNS = "id, project_id, timestamp, trace_id, span_id, trace_flags, severity_text,"
            + " severity_number, service_name, body, resource_schema_url, resource_attributes, scope_schema_url, scope_name,"
            + " scope_version, scope_attributes, log_attributes";
    private static final Set<String> SORTABLE = Set.of("timestamp", "severity_number", "service_name");
    /** The only needles {@code hasToken} takes: every other ASCII character separates tokens. */
    private static final Pattern TOKEN = Pattern.compile("[0-9A-Za-z]+");
    private static final DateTimeFormatter NANOS = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss.SSSSSSSSS")
            .withZone(ZoneOffset.UTC);
    private static final String INSTANT = "toDateTime64(?, 9, 'UTC')";

    private final ClickHouseSql clickHouseSql;
    private final ClickHouseCharts clickHouseCharts;
    private final ClickHouseSuggestions clickHouseSuggestions;

    ClickHouseLogReads(ClickHouseSql clickHouseSql, ClickHouseCharts clickHouseCharts,
            ClickHouseSuggestions clickHouseSuggestions) {
        this.clickHouseSql = clickHouseSql;
        this.clickHouseCharts = clickHouseCharts;
        this.clickHouseSuggestions = clickHouseSuggestions;
    }

    static LogRecord record(ResultRows row) {
        return new LogRecord(row.uuid("id"), row.uuid("project_id"), row.time("timestamp"), row.text("trace_id"),
                row.text("span_id"), row.integer("trace_flags"), row.text("severity_text"), row.integer("severity_number"),
                row.text("service_name"), row.text("body"), row.text("resource_schema_url"), row.map("resource_attributes"),
                row.text("scope_schema_url"), row.text("scope_name"), row.text("scope_version"), row.map("scope_attributes"),
                row.map("log_attributes"));
    }

    private static ListedLog listed(ResultRows row) {
        return new ListedLog(row.uuid("id"), row.uuid("project_id"), row.time("timestamp"), row.text("trace_id"),
                row.text("span_id"), row.integer("trace_flags"), row.text("severity_text"), row.integer("severity_number"),
                row.text("service_name"), row.text("body"), row.text("resource_schema_url"), row.json("resource_attributes"),
                row.text("scope_schema_url"), row.text("scope_name"), row.text("scope_version"), row.json("scope_attributes"),
                row.json("log_attributes"));
    }

    /**
     * Prunes the partitions, which {@code timestamp} alone cannot. The day of slack takes in a server that computed the dates
     * in another time zone.
     */
    static Sql dates(Instant from, Instant to) {
        return Sql.of(" AND timestamp_date >= ? AND timestamp_date <= ?", date(from).minusDays(1).toString(),
                date(to).plusDays(1).toString());
    }

    private static LocalDate date(Instant time) {
        return LocalDate.ofInstant(time, ZoneOffset.UTC);
    }

    private static Sql matching(LogSearch search) {
        Sql where = (search.projectIds().size() == 1 ? Sql.of("project_id = ?", search.projectIds().getFirst())
                : Sql.of("project_id IN (?)", search.projectIds()))
                .add(" AND timestamp >= ? AND timestamp <= ?", search.from(), search.to()).add(dates(search.from(), search.to()))
                .addIf(search.minSeverity() > 0, " AND severity_number >= ?", search.minSeverity())
                .addIf(!search.traceId().isEmpty(), " AND trace_id = ?", search.traceId());
        search.fields().forEach(condition -> where.add(" AND ")
                .add(FieldConditions.of(condition, "positionCaseInsensitive(" + condition.field().column() + ", ?) > 0")));
        for (LogSearch.Attribute attribute : search.attributes()) {
            String column = column(attribute.scope());
            if (column != null) {
                where.add(" AND ").add(condition(column, attribute));
            }
        }
        String text = search.search();
        if (text.isEmpty()) {
            return where;
        }
        return switch (search.searchType()) {
            case "service" -> where.add(" AND service_name ILIKE ?", ClickHouseConditions.containing(text));
            case "trace" -> where.add(" AND trace_id = ?", text);
            // Only hasToken reads the token index on the body.
            default -> TOKEN.matcher(text).matches() ? where.add(" AND hasToken(body, ?)", text)
                    : where.add(" AND body ILIKE ?", ClickHouseConditions.containing(text));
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

    /** A map answers '' for a key it lacks, so the negated conditions keep the logs without the attribute. */
    private static Sql condition(String column, LogSearch.Attribute attribute) {
        if (attribute.exists()) {
            return Sql.of((attribute.exclude() ? "NOT " : "") + "mapContains(" + column + ", ?)", attribute.key());
        }
        if (attribute.contains()) {
            return Sql.of("positionCaseInsensitive(" + column + "[?], ?) " + (attribute.exclude() ? "= 0" : "> 0"),
                    attribute.key(), attribute.value());
        }
        return Sql.of(column + "[?] " + (attribute.exclude() ? "!=" : "=") + " ?", attribute.key(), attribute.value());
    }

    @Override
    public Page<ListedLog> search(LogSearch search, Page.Request page, SortOrder order) {
        Sql where = matching(search);
        long total;
        try (TracedSpan _ = Monitoring.startSpan("logs.count")) {
            total = clickHouseSql.number(Sql.of("SELECT count() FROM log_records WHERE ").add(where));
        }
        if (total == 0) {
            return new Page<>(List.of(), 0);
        }
        String sorted = " ORDER BY " + order.column(SORTABLE, "timestamp")
                + (order.direction().equalsIgnoreCase("asc") ? " ASC" : " DESC") + ", id";
        // ClickHouse would read the bodies and attributes of every match to keep one page of them.
        Sql onPage = Sql.of("SELECT timestamp, id FROM log_records WHERE ").add(where)
                .add(sorted + " LIMIT ? OFFSET ?", page.size(), page.offset());
        try (TracedSpan _ = Monitoring.startSpan("logs.fetch")) {
            return new Page<>(clickHouseSql.list(Sql.of("SELECT " + COLUMNS + " FROM log_records PREWHERE (timestamp, id) IN (")
                    .add(onPage).add(") WHERE ").add(where).add(sorted + " LIMIT ?", page.size()),
                    ClickHouseLogReads::listed), total);
        }
    }

    @Override
    public List<LogHistogram.Counted> histogram(LogSearch search, long stepSeconds) {
        return clickHouseSql.list(Sql.of("SELECT " + ClickHouseConditions.epochBucket("timestamp", stepSeconds)
                + " AS bucket, toUInt8(" + LogHistogram.LEVEL + ") AS level, count() AS count FROM log_records WHERE ")
                .add(matching(search)).add(" GROUP BY bucket, level"),
                row -> new LogHistogram.Counted(row.number("bucket"), row.integer("level"), row.number("count")));
    }

    @Override
    public Map<UUID, Long> countByProject(LogSearch search) {
        return clickHouseSql.read(Sql.of("SELECT project_id, count() AS count FROM log_records WHERE ").add(matching(search))
                .add(" GROUP BY project_id"), rows -> {
                    Map<UUID, Long> counts = new HashMap<>();
                    while (rows.next()) {
                        counts.put(rows.uuid("project_id"), rows.number("count"));
                    }
                    return counts;
                });
    }

    @Override
    public List<String> suggest(LogSearch search, FilterSuggestion wanted) {
        return clickHouseSuggestions.read(wanted, SuggestionSource.LOGS, Sql.of("log_records WHERE ").add(matching(search)));
    }

    private static Sql values(LogSearch.Charted charted, long stepSeconds) {
        String column = column(charted.scope());
        return Sql.of("SELECT bucket, " + ClickHouseCharts.NUMBER + " FROM (SELECT "
                + ClickHouseCharts.bucket("timestamp", stepSeconds) + " AS bucket, " + column + "[?] AS raw FROM log_records WHERE ",
                charted.key()).add(matching(charted.search())).add(" AND mapContains(" + column + ", ?))", charted.key());
    }

    @Override
    public List<ChartStats> chartStats(LogSearch.Charted charted, long stepSeconds) {
        return clickHouseCharts.stats(values(charted, stepSeconds), "");
    }

    @Override
    public List<ChartBinning.Counted> chartBins(LogSearch.Charted charted, ChartBinning binning) {
        return clickHouseCharts.bins(values(charted, 0), binning, "");
    }

    @Override
    public List<LogRecord> ofSession(Breadcrumbs query) {
        return query.chronological(clickHouseSql.list(Sql.of("SELECT " + COLUMNS + " FROM log_records WHERE project_id = ?"
                + " AND session_id = ?", query.projectId(), query.sessionId()).add(dates(query.from(), query.to()))
                .add(" AND timestamp >= ? AND timestamp <= ? AND log_attributes['event.name'] NOT IN (?) ORDER BY timestamp "
                        + query.direction() + " LIMIT ?", query.from(), query.to(), Breadcrumbs.SKIPPED_EVENTS, query.limit()),
                ClickHouseLogReads::record));
    }

    @Override
    public VisitorPaths visitorPaths(VisitorPathQuery query) {
        String from = NANOS.format(query.from());
        Instant lookback = query.from().minus(SessionEnd.MAX_SPAN);
        return clickHouseSql.read(Sql.of("SELECT session_id, log_attributes['event.name'] AS event_name,"
                + " log_attributes['http.route'] AS route, timestamp < " + INSTANT + " AS before, "
                + (query.needsAttributes() ? "toJSONString(log_attributes)" : "''")
                + " AS attributes FROM log_records WHERE project_id = ?", from, query.projectId()).add(dates(lookback, query.to()))
                .add(" AND timestamp >= " + INSTANT + " AND timestamp < " + INSTANT + """
                         AND session_id <> '' AND ((event_name = 'page_view' AND trimBoth(route) <> '')
                            OR event_name IN ('session.start', 'session.end')""", NANOS.format(lookback), NANOS.format(query.to()))
                .add(query.filterRows(Sql.of(INSTANT, from)))
                .add(") ORDER BY timestamp, event_name = 'session.end', id LIMIT ?", VisitorPathReader.ROW_LIMIT + 1), rows -> {
                    VisitorPathReader reader = new VisitorPathReader(query);
                    while (rows.next()) {
                        reader.add(rows.text("session_id"), rows.text("event_name"), rows.text("route"), rows.flag("before"),
                                rows.text("attributes"));
                    }
                    return reader.result();
                });
    }
}
