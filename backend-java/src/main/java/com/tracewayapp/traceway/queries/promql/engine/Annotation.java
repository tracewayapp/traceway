package com.tracewayapp.traceway.queries.promql.engine;

import com.tracewayapp.traceway.queries.promql.parser.PositionRange;
import com.tracewayapp.traceway.queries.text.GoFloat;
import com.tracewayapp.traceway.queries.text.GoStrings;
import java.time.Instant;
import java.time.temporal.ChronoUnit;

/** A remark on a query that did run: a warning that the result may be wrong, or a hint. */
public sealed class Annotation {
    enum Operation {
        ADDITION, SUBTRACTION, AGGREGATION;

        @Override
        public String toString() {
            return name().toLowerCase(java.util.Locale.ROOT);
        }
    }

    private final boolean info;
    final String text;
    final PositionRange position;

    private Annotation(boolean info, String text, PositionRange position) {
        this.info = info;
        this.text = (info ? "PromQL info: " : "PromQL warning: ") + text;
        this.position = position;
    }

    public boolean isInfo() {
        return info;
    }

    /** Annotations with the same key are one remark. */
    String key() {
        return text;
    }

    /** What remains of this annotation and an earlier one with the same key. */
    Annotation merge(Annotation earlier) {
        return this;
    }

    /** The remark with its position in the query. */
    public String message(String query) {
        return text + " (" + position.startIn(query) + ")";
    }

    private static Annotation warning(String text, PositionRange position) {
        return new Annotation(false, text, position);
    }

    private static Annotation info(String text, PositionRange position) {
        return new Annotation(true, text, position);
    }

    private static String forMetric(String text, String metric) {
        return metric.isEmpty() ? text : text + " for metric name " + GoStrings.quote(metric);
    }

    /** A warning of a source of series, which has no position in the query. */
    public static Annotation unpositioned(String warning) {
        return new Unpositioned(warning);
    }

    static Annotation invalidQuantile(double q, PositionRange at) {
        return warning("quantile value should be between 0 and 1, got " + GoFloat.g(q), at);
    }

    static Annotation invalidRatio(double ratio, double cap, PositionRange at) {
        return warning("ratio value should be between -1 and 1, got " + GoFloat.g(ratio) + ", capping to " + GoFloat.g(cap), at);
    }

    static Annotation invalidIntegralStrategy(double strategy, PositionRange at) {
        return warning("strategy should be 0, 1, or 2 (default), using 2, got " + GoFloat.g(strategy), at);
    }

    static Annotation badBucketLabel(String metric, String label, PositionRange at) {
        return warning(forMetric("bucket label \"le\" is missing or has a malformed value of " + GoStrings.quote(label), metric), at);
    }

    static Annotation mixedFloatsAndHistograms(String metric, PositionRange at) {
        return warning("encountered a mix of histograms and floats for metric name " + GoStrings.quote(metric), at);
    }

    static Annotation mixedAggregation(PositionRange at) {
        return warning("encountered a mix of histograms and floats for aggregation", at);
    }

    static Annotation mixedClassicAndNative(String metric, PositionRange at) {
        return warning(forMetric("vector contains a mix of classic and native histograms", metric), at);
    }

    static Annotation histogramNotCounter(String metric, PositionRange at) {
        return warning("this native histogram metric is not a counter: " + GoStrings.quote(metric), at);
    }

    static Annotation histogramNotGauge(String metric, PositionRange at) {
        return warning("this native histogram metric is not a gauge: " + GoStrings.quote(metric), at);
    }

    static Annotation mixedBucketSchemas(String metric, PositionRange at) {
        return warning("vector contains a mix of histograms with exponential and custom buckets schemas for metric name "
            + GoStrings.quote(metric), at);
    }

    static Annotation incompatibleBuckets(String operator, PositionRange at) {
        return warning("incompatible bucket layout encountered for binary operator " + operator, at);
    }

    static Annotation sortInRangeQuery(PositionRange at) {
        return warning("sort is ineffective for range queries since results are always ordered by labels", at);
    }

    static Annotation resetCollision(Operation operation, PositionRange at) {
        return warning("conflicting counter resets during histogram " + operation, at);
    }

    static Annotation startTimeOverlap(String metric, PositionRange at) {
        return new StartTimeOverlap(metric, at, 1);
    }

    static Annotation possiblyNoCounter(String metric, PositionRange at) {
        return info("metric might not be a counter, name does not end in _total/_sum/_count/_bucket: " + GoStrings.quote(metric), at);
    }

    static Annotation possiblyNoCounterType(String metric, String type, PositionRange at) {
        return info("metric might not be a counter, __type__ label is not set to \"counter\" or \"histogram\", got "
            + GoStrings.quote(type) + ": " + GoStrings.quote(metric), at);
    }

    static Annotation incompatibleTypes(String left, String operator, String right, PositionRange at) {
        return info("incompatible sample types encountered for binary operator " + GoStrings.quote(operator) + ": " + left
            + " " + operator + " " + right, at);
    }

    static Annotation histogramIgnoredInAggregation(String aggregation, PositionRange at) {
        return info("ignored histogram in " + aggregation + " aggregation", at);
    }

    static Annotation histogramIgnoredInRange(String metric, PositionRange at) {
        return info("ignored histograms in a range containing both floats and histograms for metric name "
            + GoStrings.quote(metric), at);
    }

    static Annotation nanQuantile(String metric, PositionRange at) {
        return info(forMetric("input to histogram_quantile has NaN observations, result is NaN", metric), at);
    }

    static Annotation nanSkewsQuantile(String metric, PositionRange at) {
        return info(forMetric("input to histogram_quantile has NaN observations, result is skewed higher", metric), at);
    }

    static Annotation nanInFraction(String metric, PositionRange at) {
        return info(forMetric("input to histogram_fraction has NaN observations, which are excluded from all fractions", metric), at);
    }

    static Annotation reconciledBounds(Operation operation, PositionRange at) {
        return info("mismatched custom buckets were reconciled during " + operation, at);
    }

    static Annotation forcedMonotonicity(String metric, PositionRange at, long time, double minBucket, double maxBucket, double maxDiff) {
        return new ForcedMonotonicity(forMetric("input to histogram_quantile needed to be fixed for monotonicity (see "
            + "https://prometheus.io/docs/prometheus/latest/querying/functions/#histogram_quantile)", metric),
            at, time, time, minBucket, maxBucket, maxDiff, 1);
    }

    private static final class Unpositioned extends Annotation {
        private final String warning;

        Unpositioned(String warning) {
            super(false, warning, PositionRange.NONE);
            this.warning = warning;
        }

        @Override
        public String message(String query) {
            return warning;
        }
    }

    private static final class StartTimeOverlap extends Annotation {
        private final String metric;
        private final int count;

        StartTimeOverlap(String metric, PositionRange at, int count) {
            super(false, "sample has start time that overlaps with previous sample timestamp for metric "
                + GoStrings.quote(metric), at);
            this.metric = metric;
            this.count = count;
        }

        @Override
        Annotation merge(Annotation earlier) {
            return new StartTimeOverlap(metric, earlier.position, count + ((StartTimeOverlap) earlier).count);
        }

        @Override
        public String message(String query) {
            return text + (count > 1 ? " (" + count + " occurrences)" : "") + " (" + position.startIn(query) + ")";
        }
    }

    private static final class ForcedMonotonicity extends Annotation {
        private final String plainText;
        private final long minTime;
        private final long maxTime;
        private final double minBucket;
        private final double maxBucket;
        private final double maxDiff;
        private final long count;

        ForcedMonotonicity(
            String text, PositionRange at, long minTime, long maxTime, double minBucket, double maxBucket, double maxDiff, long count
        ) {
            super(true, text, at);
            this.plainText = text;
            this.minTime = minTime;
            this.maxTime = maxTime;
            this.minBucket = minBucket;
            this.maxBucket = maxBucket;
            this.maxDiff = maxDiff;
            this.count = count;
        }

        @Override
        Annotation merge(Annotation other) {
            ForcedMonotonicity earlier = (ForcedMonotonicity) other;
            return new ForcedMonotonicity(plainText, earlier.position,
                Math.min(minTime, earlier.minTime), Math.max(maxTime, earlier.maxTime),
                Math.min(minBucket, earlier.minBucket), Math.max(maxBucket, earlier.maxBucket),
                Math.max(maxDiff, earlier.maxDiff), count + earlier.count);
        }

        @Override
        public String message(String query) {
            return text + ", from buckets " + GoFloat.g(minBucket) + " to " + GoFloat.g(maxBucket) + ", with a max diff of "
                + GoFloat.g(maxDiff, 2) + ", over " + count + " samples from " + time(minTime) + " to " + time(maxTime)
                + " (" + position.startIn(query) + ")";
        }

        private static String time(long millis) {
            return Instant.ofEpochMilli(millis).truncatedTo(ChronoUnit.SECONDS).toString();
        }
    }
}
