package com.tracewayapp.traceway.query.traceql;

import com.tracewayapp.traceway.query.traceql.SpanCondition.Field;
import com.tracewayapp.traceway.repositories.telemetry.SpanTimes;
import com.tracewayapp.traceway.repositories.telemetry.sql.SqlRead;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.UUID;
import java.util.function.Function;

/**
 * The spans a query reads: those that start from {@code after} to {@code until} and meet the condition.
 *
 * @param wholeTraces reads every span of their traces as well
 * @param margin how far outside the range the other spans of such a trace are looked for
 */
public record SpanSelect(UUID projectId, Instant after, Instant until, SpanCondition condition, boolean wholeTraces, Duration margin) {
    /** Even a query within its length limit can nest deeper than a database's parser goes. Dropping a part only reads more. */
    private static final int MAX_DEPTH = 32;

    /**
     * What differs between the stores.
     *
     * @param attribute a span attribute as text, with the key as its one placeholder
     * @param isArray the condition that such a text holds an array, with {@code %s} for the expression of the text
     * @param startNanos the start of a span as a number
     * @param version orders the versions of a span
     * @param columns the ones of {@link StoredSpan}
     */
    public record Dialect(String attribute, String isArray, String startNanos, String version, String columns,
        Function<UUID, Object> projectId, Function<Instant, Object> time) {}

    private static String column(Field field) {
        return switch (field) {
            case NAME -> "name";
            case SERVICE -> "service_name";
            case STATUS -> "status_code";
            case KIND -> "span_kind";
            case DURATION -> "duration";
            case TRACE_ID -> "trace_id";
        };
    }

    private static SqlRead where(SpanCondition condition, Dialect dialect, int depth) {
        if (depth >= MAX_DEPTH) {
            return new SqlRead().add("1 = 1");
        }
        return switch (condition) {
            case SpanCondition.Any _ -> new SqlRead().add("1 = 1");
            case SpanCondition.Compare(Field field, String operator, Object value) ->
                new SqlRead().add(column(field) + " " + operator + " ?", value);
            case SpanCondition.Holds(String key, Object value) -> {
                // An array is stored as JSON, so an element can match where the text does not.
                String orArray = " OR " + dialect.isArray.formatted(dialect.attribute) + ")";
                // JSON keeps the sign of a negative zero, which equals the integer.
                yield value.equals(0L) ? new SqlRead().add("(" + dialect.attribute + " IN ('0', '-0')" + orArray, key, key)
                    : new SqlRead().add("(" + dialect.attribute + " = ?" + orArray, key, value.toString(), key);
            }
            case SpanCondition.AllOf(List<SpanCondition> parts) -> joined(parts, " AND ", dialect, depth);
            case SpanCondition.AnyOf(List<SpanCondition> parts) -> joined(parts, " OR ", dialect, depth);
        };
    }

    private static SqlRead joined(List<SpanCondition> parts, String separator, Dialect dialect, int depth) {
        SqlRead joined = new SqlRead().add("(");
        for (int i = 0; i < parts.size(); i++) {
            joined.add(i == 0 ? "" : separator).add(where(parts.get(i), dialect, depth + 1));
        }
        return joined.add(")");
    }

    /** recorded_at finds the rows, but only the original start is precise enough at the edges in every store. */
    private SqlRead range(Dialect dialect, Instant from, Instant to) {
        return new SqlRead().add("project_id = ? AND recorded_at >= ? AND recorded_at <= ? AND " + dialect.startNanos + " >= ? AND "
            + dialect.startNanos + " <= ?", dialect.projectId.apply(projectId), dialect.time.apply(from.truncatedTo(ChronoUnit.SECONDS)),
            dialect.time.apply(to.truncatedTo(ChronoUnit.SECONDS).plusSeconds(1)), SpanTimes.toNanos(from), SpanTimes.toNanos(to));
    }

    /** The SELECT of the dialect's columns, ordered by trace. */
    public SqlRead sql(Dialect dialect) {
        SqlRead matches = range(dialect, after, until);
        if (condition != SpanCondition.ANY) {
            matches.add(" AND ").add(where(condition, dialect, 0));
        }
        SqlRead ofTraces = range(dialect, after.minus(margin), until.plus(margin))
            .add(" AND trace_id IN (SELECT trace_id FROM spans_v2 WHERE ").add(matches).add(")");
        if (wholeTraces) {
            return new SqlRead().add("SELECT " + dialect.columns + " FROM spans_v2 WHERE ").add(ofTraces).add(" ORDER BY trace_id");
        }
        // Picks the version of a span before the condition is checked, as reading whole traces does, even when the winning version
        // moved out of the range.
        SqlRead read = new SqlRead().add("SELECT " + dialect.columns + " FROM (SELECT " + dialect.columns + ", start_time_unix_nano, (")
            .add(where(condition, dialect, 0))
            .add(") AS matches_span, row_number() OVER (PARTITION BY trace_id, span_id ORDER BY duration DESC, " + dialect.version
                + " DESC) AS retry_rank FROM spans_v2 WHERE ")
            .add(ofTraces).add(") AS versions WHERE retry_rank = 1 AND matches_span");
        if (margin.isPositive()) {
            read.add(" AND " + dialect.startNanos + " BETWEEN ? AND ?", SpanTimes.toNanos(after), SpanTimes.toNanos(until));
        }
        return read.add(" ORDER BY trace_id");
    }
}
