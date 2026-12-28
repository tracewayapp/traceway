package com.tracewayapp.traceway.repositories.telemetry.embedded;

import com.tracewayapp.traceway.models.telemetry.ChartStats;
import com.tracewayapp.traceway.models.telemetry.Page;
import com.tracewayapp.traceway.models.telemetry.search.Window;
import com.tracewayapp.traceway.monitoring.Monitoring;
import com.tracewayapp.traceway.monitoring.TracedSpan;
import com.tracewayapp.traceway.repositories.telemetry.ChartBinning;
import com.tracewayapp.traceway.repositories.telemetry.Row;
import com.tracewayapp.traceway.repositories.telemetry.SpanLookup;
import com.tracewayapp.traceway.repositories.telemetry.Sql;
import com.tracewayapp.traceway.repositories.telemetry.SuggestionSource;
import com.tracewayapp.traceway.repositories.telemetry.SuggestionSql;
import java.sql.SQLException;
import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Supplier;
import org.jspecify.annotations.Nullable;

/** What the two embedded telemetry stores spell differently; everything else is one SQL for both. */
public abstract sealed class EmbeddedDialect implements SuggestionSql permits SqliteDialect, DuckDbDialect {
    protected final EmbeddedSql sql;

    protected EmbeddedDialect(EmbeddedSql sql) {
        this.sql = sql;
    }

    /** The start of the slice of {@code seconds} a time falls in, in Unix seconds and counted from the epoch. */
    public abstract String bucket(String timeColumn, long seconds);

    /**
     * One value for each bucket of {@code recorded_at} that has rows, as {@code (bucket, agg_value)} in the order of time.
     *
     * @param aggregate over the rows of a bucket, NULL when it has none
     * @param rows      a table and the conditions its rows are found by; it has an index on them that goes on with {@code recorded_at}
     * @param filter    further conditions that start with AND, or nothing
     */
    public Sql perBucket(String aggregate, Sql rows, Sql filter, Window window, long seconds) {
        return Sql.of("SELECT " + bucket("recorded_at", seconds) + " AS bucket, " + aggregate + " AS agg_value FROM ").add(rows)
                .add(" AND recorded_at >= ? AND recorded_at <= ?", window.from(), window.to()).add(filter)
                .add(" GROUP BY bucket ORDER BY bucket ASC");
    }

    /** The function that reads the text at a path of a JSON column. */
    public abstract String jsonText();

    /** The value of an entry of a JSON object column, with the key as its placeholder; NULL when it lacks the key. */
    public String entry(String column) {
        return jsonText() + "(" + column + ", '$.\"' || ? || '\"')";
    }

    /** The value of the entry {@code key}, which is spelled into the SQL so that an index on it can serve. */
    public String entry(String column, String key) {
        return jsonText() + "(" + column + ", '$.\"" + key + "\"')";
    }

    /** The text of a value of {@code json_each(...) AS alias}. */
    public abstract String eachText(String alias);

    /** One row per entry of an attributes column with an expression over {@code entry}, the row of {@code json_each}. */
    protected static Sql entries(SuggestionSource.Attributes attributes, String expression, Sql from) {
        return Sql.of("SELECT " + expression + " AS candidate FROM (SELECT " + attributes.column() + " AS attributes FROM ").add(from)
                .add(") scoped, json_each(scoped.attributes) AS entry");
    }

    @Override
    public String textContains(String text) {
        return "INSTR(LOWER(" + text + "), LOWER(?)) > 0";
    }

    /** Joins the keys of a JSON object column, one row per key and one without any, as the column {@code alias.key}. */
    public abstract String joinKeys(String column, String alias);

    /** The {@code server_name} tag of a metric point. */
    public abstract String serverName();

    /** The value of a column in any one row of a group. */
    public abstract String any(String column);

    /** The value a column has in the group's row with the latest time, as {@code alias}; may add a column of its own. */
    public abstract String latest(String column, String timeColumn, String alias);

    public abstract String greatest(String a, String b);

    public abstract String least(String a, String b);

    /** Division without a remainder. */
    public abstract String quotient(String a, String b);

    /** Whether {@code time} is at most {@code minutes} after {@code start}. */
    public abstract String within(String time, String start, long minutes);

    /** Whether {@code time} is less than {@code minutes} after {@code start}. */
    public abstract String soonerThan(String time, String start, long minutes);

    /** The whole milliseconds from {@code start} to {@code end}. */
    public abstract String milliseconds(String start, String end);

    /** The length of a text column in UTF-8. */
    public abstract String byteLength(String column);

    /** The start of a span in Unix nanoseconds, as a number. */
    public abstract String spanStart();

    /** The end of a span in Unix nanoseconds, as a number. */
    public String spanEnd() {
        return spanStart().replace("start_time", "end_time");
    }

    /** How many spans a service map reads, given how many a columnar store can. */
    public int serviceMapBudget(int columnar) {
        return columnar;
    }

    /** The condition that a span belongs to a trace of a project. */
    public abstract Sql inTrace(UUID projectId, String traceId);

    /** The condition that a span belongs to one of the traces. */
    public abstract Sql inTraces(List<SpanLookup> lookups);

    /** The condition that a span of one of the projects belongs to one of the traces. */
    public abstract Sql inTraces(Collection<UUID> projects, Collection<String> traceIds);

    /** Names an index the planner would not choose by itself. */
    public abstract String useIndex(String index);

    /** Turns the text column {@code raw} into a number, or NULL when it is not a JSON number a double can hold. */
    public abstract String chartNumber();

    /** The statistics per bucket of a query of {@code (bucket, v)} rows, {@code v} being NULL where the value is not a number. */
    public abstract List<ChartStats> chartStats(Sql values);

    public List<ChartBinning.Counted> chartBins(Sql values, ChartBinning binning) {
        return sql.list(binning.counts(values, this), row -> new ChartBinning.Counted(row.integer("bin"), row.number("count")));
    }

    /**
     * Percentiles of the {@code duration} of a query's rows, for every group of its other columns named in {@code keys}, in
     * the order of the quantiles.
     */
    public abstract <K> Map<K, double[]> percentiles(Sql rows, String keys, Sql.Mapper<K> key, double... quantiles);

    /** {@link #percentiles(Sql, String, Sql.Mapper, double...)} per value of the column {@code name}. */
    public Map<String, double[]> percentilesByName(Sql rows, double... quantiles) {
        return percentiles(rows, "name", row -> row.text("name"), quantiles);
    }

    /** The percentiles over all the rows; zeros without any. */
    public double[] percentiles(Sql rows, double... quantiles) {
        return percentiles(rows, "", row -> "", quantiles).getOrDefault("", new double[quantiles.length]);
    }

    /**
     * A page of a query's rows with their number in all.
     *
     * @param counted what is counted when that takes a query of its own: the source, or the part of it that decides
     * @param source  the query from its FROM on
     */
    public abstract <T> Page<T> page(String columns, Sql counted, Sql source, String order, Page.Request page,
            Sql.Mapper<T> mapper);

    /**
     * {@link #page} with a count of its own on both stores. For the rows of a wide table: counting reads only the columns of the
     * condition, where a count next to the rows makes DuckDB read all columns of every match.
     *
     * @param spans what the names of the spans of the two queries start with; null for queries without spans of their own
     */
    public <T> Page<T> countAndFetch(@Nullable String spans, String columns, Sql counted, Sql source, String order,
            Page.Request page, Sql.Mapper<T> mapper) {
        long total = step(spans, "count", () -> sql.number(Sql.of("SELECT COUNT(*)").add(counted)));
        return new Page<>(total == 0 ? List.of() : step(spans, "fetch", () -> sql.list(Sql.of("SELECT " + columns).add(source)
                .add(" ORDER BY " + order + " LIMIT ? OFFSET ?", page.size(), page.offset()), mapper)), total);
    }

    private static <T> T step(@Nullable String spans, String name, Supplier<T> query) {
        if (spans == null) {
            return query.get();
        }
        try (TracedSpan _ = Monitoring.startSpan(spans + "." + name)) {
            return query.get();
        }
    }

    /** The time a {@link #bucket} column holds. */
    public static Instant bucketTime(Row row) throws SQLException {
        return Instant.ofEpochSecond(row.number("bucket"));
    }
}
