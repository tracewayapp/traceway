package com.tracewayapp.traceway.repositories.telemetry.embedded;

import com.tracewayapp.traceway.config.SqliteStorage;
import com.tracewayapp.traceway.models.telemetry.ChartStats;
import com.tracewayapp.traceway.models.telemetry.Page;
import com.tracewayapp.traceway.models.telemetry.search.Window;
import com.tracewayapp.traceway.repositories.telemetry.Percentiles;
import com.tracewayapp.traceway.repositories.telemetry.Row;
import com.tracewayapp.traceway.repositories.telemetry.SpanLookup;
import com.tracewayapp.traceway.repositories.telemetry.Sql;
import com.tracewayapp.traceway.repositories.telemetry.SuggestionSource;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.DoubleUnaryOperator;
import org.springframework.stereotype.Component;

@Component
@SqliteStorage
final class SqliteDialect extends EmbeddedDialect {
    private static final double[] CHART_QUANTILES = {0.5, 0.95, 0.99};
    /**
     * {@code json_valid} alone would accept the whitespace JSON allows around a value, and a number too large for a double
     * reads as infinity, which no bin, sum or JSON answer can hold.
     */
    private static final String CHART_NUMBER = "CASE WHEN raw NOT GLOB '*[^0-9eE.+-]*' AND json_valid(raw)"
            + " AND json_type(raw) IN ('integer', 'real') AND abs(CAST(raw AS REAL)) <= 1.7976931348623157e308"
            + " THEN CAST(raw AS REAL) END";

    SqliteDialect(EmbeddedSql sql) {
        super(sql);
    }

    @Override
    public String bucket(String timeColumn, long seconds) {
        return seconds <= 0 ? "0" : "(CAST(strftime('%s', " + timeColumn + ") AS INTEGER) / " + seconds + ") * " + seconds;
    }

    /**
     * SQLite would read the time out of the text of every row and sort all of them to group them. The index has them in that order:
     * it finds the first row of each bucket and those up to the next one, and no text but the bounds is a time.
     */
    @Override
    public Sql perBucket(String aggregate, Sql rows, Sql filter, Window window, long seconds) {
        if (seconds <= 0 || window.from().isBefore(Instant.EPOCH)) {
            return super.perBucket(aggregate, rows, filter, window, seconds);
        }
        String next = startOf("bucket + " + seconds);
        Sql first = Sql.of("SELECT " + bucket("min(recorded_at)", seconds) + " FROM ").add(rows);
        return Sql.of("WITH RECURSIVE slices (bucket) AS (").add(first)
                .add(" AND recorded_at >= ? AND recorded_at <= ?", window.from(), window.to())
                .add(" UNION ALL SELECT (").add(first).add(" AND recorded_at >= " + next + " AND recorded_at <= ?", window.to())
                .add(") FROM slices WHERE bucket IS NOT NULL) SELECT bucket, (SELECT " + aggregate + " FROM ").add(rows)
                // The plus keeps the end of the range from being taken for the end of the slice in the index.
                .add(" AND recorded_at >= max(?, " + startOf("bucket") + ") AND recorded_at < " + next + " AND +recorded_at <= ?",
                        window.from(), window.to()).add(filter)
                .add(") AS agg_value FROM slices WHERE bucket IS NOT NULL ORDER BY bucket ASC");
    }

    /** Unix seconds as the text a time is stored as. */
    private static String startOf(String seconds) {
        return "strftime('%Y-%m-%dT%H:%M:%S.000000000Z', " + seconds + ", 'unixepoch')";
    }

    @Override
    public String jsonText() {
        return "json_extract";
    }

    @Override
    public String eachText(String alias) {
        return alias + ".value";
    }

    @Override
    public Sql attributeKeys(SuggestionSource.Attributes attributes, Sql from) {
        return entries(attributes, "'" + attributes.prefix() + "' || entry.key", from);
    }

    @Override
    public Sql attributeValues(SuggestionSource.Attributes attributes, String key, Sql from) {
        return entries(attributes, "CAST(entry.value AS TEXT)", from).add(" WHERE entry.key = ?", key);
    }

    @Override
    public String joinKeys(String column, String alias) {
        return " LEFT JOIN json_each(" + column + ") " + alias;
    }

    @Override
    public String serverName() {
        return "json_extract(tags, '$.server_name')";
    }

    @Override
    public String any(String column) {
        return column;
    }

    /** SQLite takes a bare column from the row that holds the group's maximum. */
    @Override
    public String latest(String column, String timeColumn, String alias) {
        return column + " AS " + alias + ", MAX(" + timeColumn + ") AS " + alias + "_at";
    }

    @Override
    public String greatest(String a, String b) {
        return "MAX(" + a + ", " + b + ")";
    }

    @Override
    public String least(String a, String b) {
        return "MIN(" + a + ", " + b + ")";
    }

    @Override
    public String quotient(String a, String b) {
        return a + " / " + b;
    }

    @Override
    public String within(String time, String start, long minutes) {
        return "julianday(" + time + ") <= " + later(start, minutes);
    }

    @Override
    public String soonerThan(String time, String start, long minutes) {
        return "julianday(" + time + ") < " + later(start, minutes);
    }

    private static String later(String start, long minutes) {
        return "julianday(" + start + ")" + (minutes == 0 ? "" : " + " + minutes + " / 1440.0");
    }

    @Override
    public String milliseconds(String start, String end) {
        return "CAST(ROUND((julianday(" + end + ") - julianday(" + start + ")) * 86400000) AS INTEGER)";
    }

    @Override
    public String byteLength(String column) {
        return "length(CAST(" + column + " AS BLOB))";
    }

    @Override
    public String spanStart() {
        return "CAST(start_time_unix_nano AS INTEGER)";
    }

    @Override
    public Sql inTrace(UUID projectId, String traceId) {
        return Sql.of("project_id = ? AND trace_id = ?", projectId, traceId);
    }

    @Override
    public Sql inTraces(List<SpanLookup> lookups) {
        Sql where = Sql.of("(");
        for (int i = 0; i < lookups.size(); i++) {
            where.add((i == 0 ? "" : " OR ") + "(").add(inTrace(lookups.get(i).projectId(), lookups.get(i).traceId())).add(")");
        }
        return where.add(")");
    }

    @Override
    public Sql inTraces(Collection<UUID> projects, Collection<String> traceIds) {
        return Sql.of("trace_id IN ").addIn(traceIds);
    }

    /** SQLite reads a map about 40 times slower than the columnar stores. */
    @Override
    public int serviceMapBudget(int columnar) {
        return columnar / 4;
    }

    @Override
    public String useIndex(String index) {
        return " INDEXED BY " + index;
    }

    @Override
    public String chartNumber() {
        return CHART_NUMBER;
    }

    @Override
    public List<ChartStats> chartStats(Sql values) {
        List<ChartStats> stats = sql.list(Sql.of("""
                SELECT bucket, COUNT(*) AS present, COUNT(v) AS numeric,
                    COUNT(CASE WHEN v = CAST(v AS INTEGER) THEN 1 END) AS integral, COALESCE(SUM(v), 0) AS sum,
                    COALESCE(MIN(v), 0) AS min, COALESCE(MAX(v), 0) AS max
                FROM (""").add(values).add(") GROUP BY bucket"), row -> new ChartStats(row.number("bucket"), row.number("present"), row.number("numeric"),
                        row.number("integral"), row.decimal("sum"), row.decimal("min"), row.decimal("max"), 0, 0, 0));
        Map<Long, SortedValues> sorted = sortedValues(values);
        return stats.stream().map(row -> row.numeric() == 0 || !sorted.containsKey(row.bucket()) ? row
                : row.withPercentiles(sorted.get(row.bucket()).applyAsDouble(CHART_QUANTILES[0]),
                        sorted.get(row.bucket()).applyAsDouble(CHART_QUANTILES[1]),
                        sorted.get(row.bucket()).applyAsDouble(CHART_QUANTILES[2]))).toList();
    }

    /**
     * The values around the positions the percentiles interpolate between, since SQLite has no quantile aggregate. The
     * positions are those of the count read with them: a record stored between two reads moves every position.
     */
    private record SortedValues(long count, Map<Long, Double> at) implements DoubleUnaryOperator {
        @Override
        public double applyAsDouble(double quantile) {
            double position = (count - 1) * quantile;
            long lower = (long) Math.floor(position);
            double fraction = position - lower;
            double low = at.getOrDefault(lower, 0.0);
            return lower + 1 >= count || fraction == 0 ? low : low + fraction * (at.getOrDefault(lower + 1, 0.0) - low);
        }
    }

    private Map<Long, SortedValues> sortedValues(Sql values) {
        List<String> positions = new ArrayList<>();
        for (double quantile : CHART_QUANTILES) {
            String lower = "CAST((n - 1) * " + quantile + " AS INTEGER)";
            positions.add(lower);
            positions.add(lower + " + 1");
        }
        return sql.read(Sql.of("""
                SELECT bucket, n, rn, v FROM (
                    SELECT bucket, v, ROW_NUMBER() OVER (PARTITION BY bucket ORDER BY v) - 1 AS rn,
                        COUNT(*) OVER (PARTITION BY bucket) AS n
                    FROM (""").add(values).add(") WHERE v IS NOT NULL) WHERE rn IN (" + String.join(", ", positions) + ")"), rows -> {
                    Row row = new Row(rows);
                    Map<Long, SortedValues> sorted = new HashMap<>();
                    while (rows.next()) {
                        long count = row.number("n");
                        sorted.computeIfAbsent(row.number("bucket"), bucket -> new SortedValues(count, new HashMap<>()))
                                .at().put(row.number("rn"), row.decimal("v"));
                    }
                    return sorted;
                });
    }

    @Override
    public <T> Page<T> page(String columns, Sql counted, Sql source, String order, Page.Request page, Sql.Mapper<T> mapper) {
        return countAndFetch(null, columns, counted, source, order, page, mapper);
    }

    /** SQLite has no quantile aggregate, so every value is read and sorted here. */
    @Override
    public <K> Map<K, double[]> percentiles(Sql rows, String keys, Sql.Mapper<K> key, double... quantiles) {
        return sql.read(rows, result -> {
            Row row = new Row(result);
            Percentiles.Grouped<K> grouped = new Percentiles.Grouped<>();
            while (result.next()) {
                grouped.add(key.map(row), row.decimal("duration"));
            }
            Map<K, double[]> percentiles = new HashMap<>();
            grouped.sorted().forEach((group, sorted) ->
                    percentiles.put(group, Arrays.stream(quantiles).map(quantile -> Percentiles.of(sorted, quantile)).toArray()));
            return percentiles;
        });
    }
}
