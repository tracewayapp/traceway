package com.tracewayapp.traceway.metrics;

import com.tracewayapp.traceway.http.HttpException;
import com.tracewayapp.traceway.http.binding.Min;
import com.tracewayapp.traceway.http.binding.Required;
import com.tracewayapp.traceway.json.OmitEmpty;
import com.tracewayapp.traceway.queries.widget.WidgetQueries;
import com.tracewayapp.traceway.telemetry.histogram.HistogramAggregation;
import com.tracewayapp.traceway.telemetry.read.MetricReads;
import com.tracewayapp.traceway.util.GoQuote;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * What a widget asks for.
 *
 * @param wholeRange asks for one value per series over the whole range instead of a time series: what a stat, a rating bar
 *     or a breakdown table shows. A percentile of the range cannot be put together from the percentiles of its buckets
 */
public record MetricQueryRequest(@Required @Min(1) List<Item> queries, @Required Instant from, @Required Instant to,
                                 int intervalMinutes, @OmitEmpty boolean wholeRange) {
    /**
     * @param type a query source evaluates {@code query}; any other reads the metric {@code name}
     * @param instant a TraceQL source can request one sample even in a mixed panel
     * @param threshold the "good" limit of {@code good_ratio}; a rated catalog metric has a default
     */
    public record Item(String type, boolean instant, String query, String name, String aggregation,
                       Map<String, String> tagFilters, String groupBy, Double threshold) {
        public static final Item EMPTY = new Item("", false, "", "", "", null, "", null);

        public Item withTagFilters(Map<String, String> filters) {
            return new Item(type, instant, query, name, aggregation, filters, groupBy, threshold);
        }

        public Item withAggregation(String other) {
            return new Item(type, instant, query, name, other, tagFilters, groupBy, threshold);
        }

        Map<String, String> filters() {
            return tagFilters == null ? Map.of() : tagFilters;
        }

        List<String> groups() {
            return groupBy.isEmpty() ? List.of() : List.of(groupBy);
        }
    }

    public static final Duration MAX_RANGE = Duration.ofDays(731);
    public static final int MAX_TAG_FILTERS = 20;
    private static final int MAX_QUERIES = 50;
    private static final int MAX_INTERVAL_MINUTES = 366 * 24 * 60;
    /** A distribution answers all of them but last, and the percentiles and good_ratio besides. */
    private static final Set<String> POINT_AGGREGATIONS = Set.of("avg", "min", "max", "sum", "count", "last", "rate");

    /** What is wrong with a range, null when nothing is. */
    public static String rangeProblem(Instant from, Instant to) {
        if (to.isBefore(from)) {
            return "to must not be before from";
        }
        return Duration.between(from, to).compareTo(MAX_RANGE) > 0
                ? "the time range must be at most " + MAX_RANGE.toDays() + " days" : null;
    }

    static void requireRange(Instant from, Instant to) {
        String problem = rangeProblem(from, to);
        if (problem != null) {
            throw HttpException.invalid(problem);
        }
    }

    static void requireFewFilters(Map<String, String> tagFilters) {
        if (tagFilters != null && tagFilters.size() > MAX_TAG_FILTERS) {
            throw HttpException.invalid("a maximum of " + MAX_TAG_FILTERS + " tag filters can be applied per query");
        }
    }

    /** The request with its bucket size settled, or the refusal of one that cannot be answered. */
    MetricQueryRequest checked() {
        if (queries.size() > MAX_QUERIES) {
            throw HttpException.invalid("a maximum of " + MAX_QUERIES + " queries can be requested at once");
        }
        requireRange(from, to);
        List<Item> items = queries.stream().map(q -> q == null ? Item.EMPTY : q).toList();
        items.forEach(MetricQueryRequest::check);
        return new MetricQueryRequest(items, from, to, bucketMinutes(), wholeRange);
    }

    private static void check(Item q) {
        requireFewFilters(q.tagFilters);
        if (WidgetQueries.isQuerySource(q.type)) {
            String problem = WidgetQueries.validate(q.type, q.query);
            if (!problem.isEmpty()) {
                throw HttpException.invalid(problem);
            }
            return;
        }
        if (q.name.isEmpty()) {
            throw HttpException.invalid("every query needs a metric name");
        }
        if (!q.aggregation.isEmpty() && !POINT_AGGREGATIONS.contains(q.aggregation)
                && !HistogramAggregation.isHistogramOnly(q.aggregation)) {
            throw HttpException.invalid("unknown aggregation " + GoQuote.quote(q.aggregation)
                    + "; use one of avg, min, max, sum, count, last, rate, p50, p75, p90, p95, p99, good_ratio");
        }
    }

    private int bucketMinutes() {
        Duration range = Duration.between(from, to);
        int minutes = wholeRange ? (int) Math.min(range.toMinutes() + 1, MAX_INTERVAL_MINUTES) : intervalMinutes;
        if (minutes <= 0) {
            minutes = ChartIntervals.minutesFor(range);
        }
        if (minutes > MAX_INTERVAL_MINUTES) {
            throw HttpException.invalid("intervalMinutes must be at most " + MAX_INTERVAL_MINUTES);
        }
        return Math.max(minutes, ChartIntervals.smallest(range, MetricReads.MAX_BUCKETS));
    }
}
