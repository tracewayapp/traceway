package com.tracewayapp.traceway.services.prometheus;

import com.tracewayapp.traceway.query.QueryError;
import com.tracewayapp.traceway.query.api.Parameters;
import com.tracewayapp.traceway.query.api.QueryForm;
import com.tracewayapp.traceway.query.promql.engine.Interruption;
import com.tracewayapp.traceway.query.promql.labels.Matcher;
import com.tracewayapp.traceway.query.promquery.MetricLookup;
import com.tracewayapp.traceway.query.promquery.PromQuery;
import com.tracewayapp.traceway.query.text.ByteText;
import com.tracewayapp.traceway.util.Strings;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.function.Function;
import org.jspecify.annotations.Nullable;

/** Reads the parameters of the Prometheus API. What it cannot use is a {@link QueryError}. */
final class PrometheusParameters {
    static final String QUERY = "query";
    private static final Duration DEFAULT_LOOKUP_RANGE = Duration.ofHours(24);
    private static final Duration MAX_RANGE = Duration.ofDays(731);

    private final QueryForm form;

    PrometheusParameters(QueryForm form) {
        this.form = form;
    }

    /** The times a query is evaluated at. @param step null for the end alone */
    record Evaluation(Instant start, Instant end, @Nullable Duration step) {}

    static QueryError invalid(String parameter, String problem) {
        return QueryError.badData("invalid parameter \"" + parameter + "\": " + problem);
    }

    private <T> T read(String parameter, Function<String, T> parse) {
        try {
            return parse.apply(form.get(parameter));
        } catch (QueryError e) {
            throw invalid(parameter, e.getMessage());
        }
    }

    private Instant time(String parameter, Instant otherwise) {
        return form.has(parameter) ? read(parameter, Parameters::prometheusTime) : otherwise;
    }

    private Instant requiredTime(String parameter) {
        if (!form.has(parameter)) {
            throw invalid(parameter, "missing");
        }
        return read(parameter, Parameters::prometheusTime);
    }

    Evaluation instant() {
        Instant at = time("time", Instant.now());
        return new Evaluation(at, at, null);
    }

    Evaluation range() {
        Instant start = requiredTime("start");
        Instant end = requiredTime("end");
        requireOrder(start, end);
        Duration range = Duration.between(start, end);
        if (range.compareTo(MAX_RANGE) > 0) {
            throw QueryError.badData("the time range must be at most " + MAX_RANGE.toDays() + " days");
        }
        Duration step = read("step", Parameters::duration);
        Parameters.requireStep(step);
        if (range.dividedBy(step) > PromQuery.MAX_POINTS_PER_SERIES) {
            throw QueryError.badData("exceeded maximum resolution of " + PromQuery.MAX_POINTS_PER_SERIES
                    + " points per timeseries. Try decreasing the query resolution (?step=XX)");
        }
        return new Evaluation(start, end, step);
    }

    private static void requireOrder(Instant start, Instant end) {
        if (end.isBefore(start)) {
            throw QueryError.badData("end timestamp must not be before start time");
        }
    }

    String query() {
        String query = form.get(QUERY);
        if (Strings.trimSpace(query).isEmpty()) {
            throw invalid(QUERY, "empty query");
        }
        return query;
    }

    /** Zero for none. */
    int limit() {
        if (!form.has("limit")) {
            return 0;
        }
        Long limit = ByteText.tryParseLong(form.get("limit"));
        if (limit == null || limit < 0) {
            throw QueryError.badData("limit must be a non-negative number");
        }
        return (int) Math.min(limit, Integer.MAX_VALUE);
    }

    @Nullable Duration lookback() {
        if (!form.has("lookback_delta")) {
            return null;
        }
        Duration lookback = read("lookback_delta", Parameters::duration);
        if (lookback.isNegative()) {
            throw invalid("lookback_delta", "must be positive");
        }
        return lookback;
    }

    /** A client can shorten the time a query may take, not extend it. */
    Duration timeout() {
        if (!form.has("timeout")) {
            return PromQuery.TIMEOUT;
        }
        Duration timeout = read("timeout", Parameters::duration);
        if (!timeout.isPositive()) {
            throw invalid("timeout", "must be positive");
        }
        return timeout.compareTo(PromQuery.TIMEOUT) < 0 ? timeout : PromQuery.TIMEOUT;
    }

    /** The one metric whose metadata is asked for, empty for all. */
    String metric() {
        return form.get("metric");
    }

    MetricLookup lookup(UUID projectId) {
        Instant end = time("end", Instant.now());
        Instant start = time("start", end.minus(DEFAULT_LOOKUP_RANGE));
        requireOrder(start, end);
        // Clients such as Grafana ask for every label since the epoch; nothing older than the longest metric range is read.
        if (Duration.between(start, end).compareTo(MAX_RANGE) > 0) {
            start = end.minus(MAX_RANGE);
        }
        return new MetricLookup(projectId, selectors(), start, end, Interruption.after(PromQuery.TIMEOUT));
    }

    MetricLookup lookupWithSelector(UUID projectId) {
        MetricLookup lookup = lookup(projectId);
        if (lookup.selectors().isEmpty()) {
            throw QueryError.badData("no match[] parameter provided");
        }
        return lookup;
    }

    private List<List<Matcher>> selectors() {
        List<String> selectors = form.all("match[]");
        if (selectors.size() > PromQuery.MAX_MATCH_SELECTORS) {
            throw QueryError.badData(selectors.size() + " match[] selectors were sent; send at most "
                    + PromQuery.MAX_MATCH_SELECTORS);
        }
        return selectors.stream().map(PromQuery::parseSelector).toList();
    }
}
