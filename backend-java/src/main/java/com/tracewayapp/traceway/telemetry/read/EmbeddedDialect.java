package com.tracewayapp.traceway.telemetry.read;

import com.tracewayapp.traceway.config.Storage;
import com.tracewayapp.traceway.monitoring.Monitoring;
import com.tracewayapp.traceway.monitoring.TracedSpan;
import java.sql.SQLException;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Supplier;

/** What the two embedded telemetry stores spell differently; everything else is one SQL for both. */
public sealed interface EmbeddedDialect permits SqliteDialect, DuckDbDialect {
    static EmbeddedDialect of(Storage storage) {
        return switch (storage) {
            case SQLITE -> new SqliteDialect();
            case DUCKDB -> new DuckDbDialect();
            case PGCH -> throw new IllegalArgumentException("ClickHouse is not an embedded store");
        };
    }

    /** The start of the slice of {@code seconds} a time falls in, in Unix seconds and counted from the epoch. */
    String bucket(String timeColumn, long seconds);

    /** The function that reads the text at a path of a JSON column. */
    String jsonText();

    /** The value of an entry of a JSON object column, with the key as its placeholder; NULL when it lacks the key. */
    default String entry(String column) {
        return jsonText() + "(" + column + ", '$.\"' || ? || '\"')";
    }

    /** The value of the entry {@code key}, which is spelled into the SQL so that an index on it can serve. */
    default String entry(String column, String key) {
        return jsonText() + "(" + column + ", '$.\"" + key + "\"')";
    }

    /** The text of a value of {@code json_each(...) AS alias}. */
    String eachText(String alias);

    /** Joins the keys of a JSON object column, one row per key and one without any, as the column {@code alias.key}. */
    String joinKeys(String column, String alias);

    /** The {@code server_name} tag of a metric point. */
    String serverName();

    /** The value of a column in any one row of a group. */
    String any(String column);

    /** The value a column has in the group's row with the latest time, as {@code alias}; may add a column of its own. */
    String latest(String column, String timeColumn, String alias);

    String greatest(String a, String b);

    String least(String a, String b);

    /** Division without a remainder. */
    String quotient(String a, String b);

    /** Whether {@code time} is at most {@code minutes} after {@code start}. */
    String within(String time, String start, long minutes);

    /** Whether {@code time} is less than {@code minutes} after {@code start}. */
    String soonerThan(String time, String start, long minutes);

    /** The whole milliseconds from {@code start} to {@code end}. */
    String milliseconds(String start, String end);

    /** The length of a text column in UTF-8. */
    String byteLength(String column);

    /** The start of a span in Unix nanoseconds, as a number. */
    String spanStart();

    /** The condition that a span belongs to a trace of a project. */
    Sql inTrace(UUID projectId, String traceId);

    /** The condition that a span belongs to one of the traces. */
    Sql inTraces(List<SpanLookup> lookups);

    /** Names an index the planner would not choose by itself. */
    String useIndex(String index);

    /** Turns the text column {@code raw} into a number, or NULL when it is not a JSON number a double can hold. */
    String chartNumber();

    /** The statistics per bucket of a query of {@code (bucket, v)} rows, {@code v} being NULL where the value is not a number. */
    List<ChartStats> chartStats(Sql values);

    default List<ChartBinning.Counted> chartBins(Sql values, ChartBinning binning) {
        return binning.count(values, this);
    }

    /**
     * Percentiles of the {@code duration} of a query's rows, for every group of its other columns named in {@code keys}, in
     * the order of the quantiles.
     */
    <K> Map<K, double[]> percentiles(Sql rows, String keys, Sql.Mapper<K> key, double... quantiles);

    /** {@link #percentiles(Sql, String, Sql.Mapper, double...)} per value of the column {@code name}. */
    default Map<String, double[]> percentilesByName(Sql rows, double... quantiles) {
        return percentiles(rows, "name", row -> row.text("name"), quantiles);
    }

    /** The percentiles over all the rows; zeros without any. */
    default double[] percentiles(Sql rows, double... quantiles) {
        return percentiles(rows, "", row -> "", quantiles).getOrDefault("", new double[quantiles.length]);
    }

    /**
     * A page of a query's rows with their number in all.
     *
     * @param counted what is counted when that takes a query of its own: the source, or the part of it that decides
     * @param source  the query from its FROM on
     */
    default <T> Page<T> page(String columns, Sql counted, Sql source, String order, Page.Request page, Sql.Mapper<T> mapper) {
        return page(null, columns, counted, source, order, page, mapper);
    }

    /** @param spans what the names of the spans of the queries start with; null for queries without spans of their own */
    <T> Page<T> page(String spans, String columns, Sql counted, Sql source, String order, Page.Request page, Sql.Mapper<T> mapper);

    /** Runs one of the queries of a page. */
    static <T> T step(String spans, String name, Supplier<T> query) {
        if (spans == null) {
            return query.get();
        }
        try (TracedSpan _ = Monitoring.startSpan(spans + "." + name)) {
            return query.get();
        }
    }

    /** The time a {@link #bucket} column holds. */
    static Instant bucketTime(Row row) throws SQLException {
        return Instant.ofEpochSecond(row.number("bucket"));
    }
}
