package com.tracewayapp.traceway.services.metrics;

import com.tracewayapp.traceway.dto.metrics.MetricQueryItem;
import com.tracewayapp.traceway.dto.metrics.MetricQueryRequest;
import com.tracewayapp.traceway.error.ApiException;
import com.tracewayapp.traceway.models.telemetry.histogram.HistogramAggregation;
import com.tracewayapp.traceway.repositories.telemetry.MetricReads;
import com.tracewayapp.traceway.services.metrics.widget.WidgetQueries;
import com.tracewayapp.traceway.util.Quoting;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.jspecify.annotations.Nullable;

/** What may be asked of metrics at once. Every method refuses by throwing. */
public final class MetricQueryRules {
    public static final Duration MAX_RANGE = Duration.ofDays(731);
    public static final int MAX_TAG_FILTERS = 20;
    private static final int MAX_QUERIES = 50;
    private static final int MAX_INTERVAL_MINUTES = 366 * 24 * 60;
    /** A distribution answers all of them but last, and the percentiles and good_ratio besides. */
    private static final Set<String> POINT_AGGREGATIONS = Set.of("avg", "min", "max", "sum", "count", "last", "rate");

    private MetricQueryRules() {}

    public static void requireRange(Instant from, Instant to) {
        if (to.isBefore(from)) {
            throw ApiException.invalid("to must not be before from");
        }
        if (Duration.between(from, to).compareTo(MAX_RANGE) > 0) {
            throw ApiException.invalid("the time range must be at most " + MAX_RANGE.toDays() + " days");
        }
    }

    static void requireFewFilters(@Nullable Map<String, String> tagFilters) {
        if (tagFilters != null && tagFilters.size() > MAX_TAG_FILTERS) {
            throw ApiException.invalid("a maximum of " + MAX_TAG_FILTERS + " tag filters can be applied per query");
        }
    }

    /** The request with the width of its buckets settled. */
    static MetricQueryRequest checked(MetricQueryRequest request) {
        if (request.queries().size() > MAX_QUERIES) {
            throw ApiException.invalid("a maximum of " + MAX_QUERIES + " queries can be requested at once");
        }
        requireRange(request.from(), request.to());
        List<MetricQueryItem> queries = request.queries().stream()
                .map(query -> query == null ? MetricQueryItem.EMPTY : query).toList();
        queries.forEach(MetricQueryRules::check);
        return new MetricQueryRequest(queries, request.from(), request.to(), bucketMinutes(request), request.wholeRange());
    }

    private static void check(MetricQueryItem query) {
        requireFewFilters(query.tagFilters());
        if (WidgetQueries.isQuerySource(query.type())) {
            String problem = WidgetQueries.validate(query.type(), query.query());
            if (!problem.isEmpty()) {
                throw ApiException.invalid(problem);
            }
            return;
        }
        if (query.name().isEmpty()) {
            throw ApiException.invalid("every query needs a metric name");
        }
        String aggregation = query.aggregation();
        if (!aggregation.isEmpty() && !POINT_AGGREGATIONS.contains(aggregation)
                && !HistogramAggregation.isHistogramOnly(aggregation)) {
            throw ApiException.invalid("unknown aggregation " + Quoting.quote(aggregation)
                    + "; use one of avg, min, max, sum, count, last, rate, p50, p75, p90, p95, p99, good_ratio");
        }
    }

    private static int bucketMinutes(MetricQueryRequest request) {
        Duration range = Duration.between(request.from(), request.to());
        int minutes = request.wholeRange() ? (int) Math.min(range.toMinutes() + 1, MAX_INTERVAL_MINUTES)
                : request.intervalMinutes();
        if (minutes <= 0) {
            minutes = ChartIntervals.minutesFor(range);
        }
        if (minutes > MAX_INTERVAL_MINUTES) {
            throw ApiException.invalid("intervalMinutes must be at most " + MAX_INTERVAL_MINUTES);
        }
        return Math.max(minutes, ChartIntervals.smallest(range, MetricReads.MAX_BUCKETS));
    }
}
