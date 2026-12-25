package com.tracewayapp.traceway.services.loki;

import com.tracewayapp.traceway.query.QueryError;
import com.tracewayapp.traceway.query.api.Parameters;
import com.tracewayapp.traceway.query.api.QueryForm;
import com.tracewayapp.traceway.query.logql.LogLookup;
import com.tracewayapp.traceway.query.logql.LogQuery;
import com.tracewayapp.traceway.query.promql.engine.Interruption;
import com.tracewayapp.traceway.query.promql.labels.Matcher;
import com.tracewayapp.traceway.query.text.ByteText;
import com.tracewayapp.traceway.query.text.QueryDuration;
import com.tracewayapp.traceway.util.Strings;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import org.jspecify.annotations.Nullable;

/** Reads the parameters of the Loki API. What it cannot use is a {@link QueryError}. */
final class LokiParameters {
    private static final Duration DEFAULT_LOOKUP_RANGE = Duration.ofHours(6);
    private static final Duration DEFAULT_QUERY_RANGE = Duration.ofHours(1);
    /** About how many points a range query without a step has. */
    private static final int DEFAULT_POINTS = 250;

    private final QueryForm form;

    LokiParameters(QueryForm form) {
        this.form = form;
    }

    record Range(Instant start, Instant end) {
        Duration length() {
            return Duration.between(start, end);
        }
    }

    /** When an instant query is evaluated. */
    Instant time() {
        return time("time", Instant.now());
    }

    private Instant time(String parameter, Instant otherwise) {
        if (!form.has(parameter)) {
            return otherwise;
        }
        try {
            return Parameters.lokiTime(form.get(parameter));
        } catch (QueryError e) {
            throw QueryError.badData("invalid " + parameter + ": " + e.getMessage());
        }
    }

    /** The least time between two lines of an answer. */
    @Nullable Duration interval() {
        return duration("interval");
    }

    private @Nullable Duration duration(String parameter) {
        if (!form.has(parameter)) {
            return null;
        }
        String text = form.get(parameter);
        try {
            Duration duration = Parameters.duration(text);
            if (!duration.isNegative()) {
                return duration;
            }
        } catch (QueryError e) {
            // Refused like a negative one.
        }
        throw QueryError.badData("invalid " + parameter + ": " + text);
    }

    Range queryRange() {
        Range range = range(DEFAULT_QUERY_RANGE);
        if (range.length().compareTo(LogQuery.MAX_RANGE) > 0) {
            throw QueryError.badData("the query time range exceeds the limit (query length: " + format(range.length())
                    + ", limit: " + format(LogQuery.MAX_RANGE) + ")");
        }
        return range;
    }

    /** @param length how far back a request without a start looks */
    private Range range(Duration length) {
        Instant end = time("end", Instant.now());
        Duration since = form.has("start") ? null : duration("since");
        Instant start = time("start", end.minus(since == null ? length : since));
        if (end.isBefore(start)) {
            throw QueryError.badData("the end timestamp must not be before the start time");
        }
        if (!Parameters.fitsNanos(start.minusNanos(1))) {
            throw QueryError.badData("start outside nanosecond range");
        }
        return new Range(start, end);
    }

    /** In nanoseconds, of which a long holds about 292 years. */
    private static String format(Duration duration) {
        boolean fits = duration.compareTo(Duration.ofNanos(Long.MAX_VALUE)) < 0;
        return QueryDuration.format(fits ? duration.toNanos() : Long.MAX_VALUE);
    }

    String query() {
        String query = form.get("query");
        if (Strings.trimSpace(query).isEmpty()) {
            throw QueryError.badData("query parameter is required");
        }
        return query;
    }

    Duration step(Range range) {
        if (!form.has("step")) {
            return Duration.ofSeconds(Math.max(1, range.length().dividedBy(DEFAULT_POINTS).toSeconds()));
        }
        Duration step;
        try {
            step = Parameters.duration(form.get("step"));
        } catch (QueryError e) {
            throw QueryError.badData("invalid step: " + e.getMessage());
        }
        Parameters.requireStep(step);
        return step;
    }

    int limit() {
        if (!form.has("limit")) {
            return LogQuery.DEFAULT_LIMIT;
        }
        Long limit = ByteText.tryParseLong(form.get("limit"));
        if (limit == null || limit <= 0) {
            throw QueryError.badData("limit must be a positive number");
        }
        if (limit > LogQuery.MAX_LIMIT) {
            throw QueryError.badData("max entries limit per query exceeded, limit > max_entries_limit_per_query (" + limit
                    + " > " + LogQuery.MAX_LIMIT + ")");
        }
        return limit.intValue();
    }

    /** Whether the oldest lines come first. */
    boolean isForward() {
        String direction = form.get("direction");
        return switch (direction.toLowerCase(Locale.ROOT)) {
            case "", "backward" -> false;
            case "forward" -> true;
            default -> throw QueryError.badData("invalid direction " + ByteText.quote(direction)
                    + ": must be forward or backward");
        };
    }

    /** Looks at the lines that the selectors of these parameters pick, in the last hours a query could reach. */
    LogLookup lookup(UUID projectId, String... selectorParameters) {
        Range range = range(DEFAULT_LOOKUP_RANGE);
        Instant earliest = range.end.minus(LogQuery.MAX_RANGE);
        long count = Arrays.stream(selectorParameters).mapToLong(parameter -> form.all(parameter).size()).sum();
        if (count > LogQuery.MAX_SELECTORS) {
            throw QueryError.badData(count + " selectors were sent; send at most " + LogQuery.MAX_SELECTORS);
        }
        List<List<Matcher>> selectors = new ArrayList<>();
        for (String parameter : selectorParameters) {
            form.all(parameter).stream().map(text -> selector(parameter, text)).filter(matchers -> !matchers.isEmpty())
                    .forEach(selectors::add);
        }
        return new LogLookup(projectId, selectors, range.start.isBefore(earliest) ? earliest : range.start, range.end,
                Interruption.after(LogQuery.TIMEOUT));
    }

    private static List<Matcher> selector(String parameter, String text) {
        try {
            return LogQuery.parseSelector(text);
        } catch (QueryError e) {
            throw QueryError.badData("invalid " + parameter + ": " + e.getMessage());
        }
    }
}
