package com.tracewayapp.traceway.repositories.telemetry.embedded;

import com.tracewayapp.traceway.config.DuckDbStorage;
import com.tracewayapp.traceway.models.telemetry.ChartStats;
import com.tracewayapp.traceway.models.telemetry.Page;
import com.tracewayapp.traceway.repositories.telemetry.Row;
import com.tracewayapp.traceway.repositories.telemetry.SpanLookup;
import com.tracewayapp.traceway.repositories.telemetry.Sql;
import com.tracewayapp.traceway.repositories.telemetry.SuggestionSource;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.stereotype.Component;

@Component
@DuckDbStorage
final class DuckDbDialect extends EmbeddedDialect {
    /** RE2 would take {@code "1."} or {@code " 12"} from a cast, so the text must look like a JSON number first. */
    private static final String CHART_NUMBER = "CASE WHEN regexp_full_match(raw,"
            + " '^-{0,1}(0|[1-9][0-9]*)([.][0-9]+){0,1}([eE][-+]{0,1}[0-9]+){0,1}$')"
            + " AND abs(TRY_CAST(raw AS DOUBLE)) <= 1.7976931348623157e308 THEN TRY_CAST(raw AS DOUBLE) END";

    DuckDbDialect(EmbeddedSql sql) {
        super(sql);
    }

    /** DuckDB counts buckets of less than a day from 2000-01-03 unless it is told where to start. */
    @Override
    public String bucket(String timeColumn, long seconds) {
        return seconds <= 0 ? "CAST(0 AS BIGINT)" : "CAST(epoch(time_bucket(to_seconds(" + seconds + "), " + timeColumn
                + ", TIMESTAMP '1970-01-01')) AS BIGINT)";
    }

    @Override
    public String jsonText() {
        return "json_extract_string";
    }

    @Override
    public String eachText(String alias) {
        return "json_extract_string(" + alias + ".value, '$')";
    }

    @Override
    public Sql attributeKeys(SuggestionSource.Attributes attributes, Sql from) {
        return Sql.of("SELECT '" + attributes.prefix() + "' || unnest(json_keys(" + attributes.column() + ")) AS candidate FROM ")
                .add(from);
    }

    @Override
    public Sql attributeValues(SuggestionSource.Attributes attributes, String key, Sql from) {
        return entries(attributes, eachText("entry"), from).add(" WHERE entry.key = ?", key);
    }

    @Override
    public String joinKeys(String column, String alias) {
        return " LEFT JOIN LATERAL unnest(json_keys(" + column + ")) AS " + alias + "(key) ON true";
    }

    @Override
    public String serverName() {
        return "server_name";
    }

    @Override
    public String any(String column) {
        return "ANY_VALUE(" + column + ")";
    }

    @Override
    public String latest(String column, String timeColumn, String alias) {
        return "arg_max(" + column + ", " + timeColumn + ") AS " + alias;
    }

    @Override
    public String greatest(String a, String b) {
        return "greatest(" + a + ", " + b + ")";
    }

    @Override
    public String least(String a, String b) {
        return "least(" + a + ", " + b + ")";
    }

    @Override
    public String quotient(String a, String b) {
        return a + " // " + b;
    }

    @Override
    public String within(String time, String start, long minutes) {
        return time + " <= " + later(start, minutes);
    }

    @Override
    public String soonerThan(String time, String start, long minutes) {
        return time + " < " + later(start, minutes);
    }

    private static String later(String start, long minutes) {
        return minutes == 0 ? start : start + " + INTERVAL " + minutes + " MINUTE";
    }

    @Override
    public String milliseconds(String start, String end) {
        return "epoch_ms(" + end + ") - epoch_ms(" + start + ")";
    }

    @Override
    public String byteLength(String column) {
        return "octet_length(encode(" + column + "))";
    }

    @Override
    public String spanStart() {
        return "start_time_unix_nano";
    }

    /** {@code trace_key} is the only indexed column. */
    @Override
    public Sql inTrace(UUID projectId, String traceId) {
        return Sql.of("trace_key = ?", traceKey(projectId, traceId));
    }

    @Override
    public Sql inTraces(List<SpanLookup> lookups) {
        return Sql.of("trace_key IN ").addIn(lookups.stream()
                .map(lookup -> traceKey(lookup.projectId(), lookup.traceId())).distinct().toList());
    }

    @Override
    public Sql inTraces(Collection<UUID> projects, Collection<String> traceIds) {
        return Sql.of("trace_key IN ").addIn(projects.stream()
                .flatMap(project -> traceIds.stream().map(traceId -> traceKey(project, traceId))).toList());
    }

    @Override
    public String useIndex(String index) {
        return "";
    }

    @Override
    public String chartNumber() {
        return CHART_NUMBER;
    }

    @Override
    public List<ChartStats> chartStats(Sql values) {
        return sql.list(Sql.of("""
                SELECT bucket, COUNT(*) AS present, COUNT(v) AS numeric, COUNT(CASE WHEN v = floor(v) THEN 1 END) AS integral,
                    COALESCE(SUM(v), 0) AS sum, COALESCE(MIN(v), 0) AS min, COALESCE(MAX(v), 0) AS max,
                    COALESCE(quantile_cont(v, 0.5), 0) AS p50, COALESCE(quantile_cont(v, 0.95), 0) AS p95,
                    COALESCE(quantile_cont(v, 0.99), 0) AS p99
                FROM (""").add(values).add(") AS chart GROUP BY bucket"), row -> new ChartStats(row.number("bucket"), row.number("present"), row.number("numeric"),
                        row.number("integral"), row.decimal("sum"), row.decimal("min"), row.decimal("max"), row.decimal("p50"),
                        row.decimal("p95"), row.decimal("p99")));
    }

    /** The total comes with the rows of one scan; only a page past the last row has none to carry it. */
    @Override
    public <T> Page<T> page(String spans, String columns, Sql counted, Sql source, String order, Page.Request page,
            Sql.Mapper<T> mapper) {
        long[] total = {0};
        List<T> rows = EmbeddedDialect.step(spans, "fetch_and_count", () -> sql.list(Sql.of("SELECT " + columns
                + ", COUNT(*) OVER () AS total").add(source).add(" ORDER BY " + order + " LIMIT ? OFFSET ?", page.size(), page
                .offset()), row -> {
                    total[0] = row.number("total");
                    return mapper.map(row);
                }));
        return new Page<>(rows, rows.isEmpty() && page.number() > 1
                ? EmbeddedDialect.step(spans, "count", () -> sql.number(Sql.of("SELECT COUNT(*)").add(counted))) : total[0]);
    }

    @Override
    public <K> Map<K, double[]> percentiles(Sql rows, String keys, Sql.Mapper<K> key, double... quantiles) {
        Sql query = Sql.of("SELECT " + (keys.isEmpty() ? "" : keys + ", "));
        for (int i = 0; i < quantiles.length; i++) {
            query.add((i == 0 ? "" : ", ") + "quantile_cont(duration, " + quantiles[i] + ") AS q" + i);
        }
        return sql.read(query.add(" FROM (").add(rows).add(") AS durations" + (keys.isEmpty() ? "" : " GROUP BY " + keys)),
                result -> {
            Row row = new Row(result);
            Map<K, double[]> percentiles = new HashMap<>();
            while (result.next()) {
                double[] values = new double[quantiles.length];
                for (int i = 0; i < values.length; i++) {
                    values[i] = row.decimal("q" + i);
                }
                percentiles.put(key.map(row), values);
            }
            return percentiles;
        });
    }

    /** The one indexed column of spans_v2, so it covers project and trace together. */
    static String traceKey(UUID projectId, String traceId) {
        return projectId + ":" + traceId;
    }
}
