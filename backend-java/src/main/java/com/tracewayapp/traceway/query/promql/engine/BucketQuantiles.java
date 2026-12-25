package com.tracewayapp.traceway.query.promql.engine;

import com.tracewayapp.traceway.query.promql.histogram.Bucket;
import com.tracewayapp.traceway.query.promql.histogram.FloatHistogram;
import com.tracewayapp.traceway.query.promql.parser.PositionRange;
import com.tracewayapp.traceway.util.PortableMath;
import java.util.List;

/** Quantiles and fractions of the observations in a native histogram. */
final class BucketQuantiles {
    private BucketQuantiles() {}

    static double quantile(double q, FloatHistogram h, String metric, PositionRange position, Annotations annotations) {
        if (q < 0) {
            return Double.NEGATIVE_INFINITY;
        }
        if (q > 1) {
            return Double.POSITIVE_INFINITY;
        }
        if (h.count() == 0 || Double.isNaN(q)) {
            return Double.NaN;
        }
        // NaN observations are in no bucket. They count as above all others, so only an upward walk finds the rank.
        boolean hasNaN = Double.isNaN(h.sum());
        boolean upwards = hasNaN || q < 0.5;
        List<Bucket> buckets = upwards ? h.all() : h.allReversed();
        double rank = (upwards ? q : 1 - q) * h.count();
        double count = 0;
        Bucket bucket = new Bucket(0, 0, false, false, 0, 0);
        int next = 0;
        while (next < buckets.size()) {
            bucket = buckets.get(next++);
            if (bucket.count() == 0) {
                continue;
            }
            count += bucket.count();
            if (count >= rank) {
                break;
            }
        }
        double lower = bucket.lower();
        double upper = bucket.upper();
        boolean custom = h.usesCustomBuckets();
        if (custom) {
            if (lower == Double.NEGATIVE_INFINITY) {
                if (upper <= 0) {
                    return upper;
                }
                lower = 0;
            } else if (upper == Double.POSITIVE_INFINITY) {
                return lower;
            }
        } else if (lower < 0 && upper > 0) {
            if (!h.hasNegativeBuckets() && h.hasPositiveBuckets()) {
                lower = 0;
            } else if (!h.hasPositiveBuckets() && h.hasNegativeBuckets()) {
                upper = 0;
            }
        }
        count = count > h.count() ? h.count() : count;
        if (count < rank) {
            if (hasNaN) {
                annotations.add(Annotation.nanQuantile(metric, position));
                return Double.NaN;
            }
            return upper;
        }
        rank = upwards ? rank - (count - bucket.count()) : count - rank;
        if (hasNaN) {
            for (Bucket rest : buckets.subList(next, buckets.size())) {
                count += rest.count();
            }
            if (count < h.count()) {
                annotations.add(Annotation.nanSkewsQuantile(metric, position));
            }
        }
        double fraction = rank / bucket.count();
        if (custom || lower <= 0 && upper >= 0) {
            return lower + (upper - lower) * fraction;
        }
        double logLower = PortableMath.log2(Math.abs(lower));
        double logUpper = PortableMath.log2(Math.abs(upper));
        return lower > 0 ? PortableMath.exp2(logLower + (logUpper - logLower) * fraction)
            : -PortableMath.exp2(logUpper + (logLower - logUpper) * (1 - fraction));
    }

    /** The share of observations between two values. */
    static double fraction(
        double lower, double upper, FloatHistogram h, String metric, PositionRange position, Annotations annotations
    ) {
        if (h.count() == 0 || Double.isNaN(lower) || Double.isNaN(upper)) {
            return Double.NaN;
        }
        if (lower >= upper) {
            return 0;
        }
        double count = 0;
        Rank below = new Rank(lower);
        Rank upTo = new Rank(upper);
        List<Bucket> buckets = h.all();
        int next = 0;
        double rank = 0;
        while (next < buckets.size()) {
            Bucket bucket = buckets.get(next++);
            count += bucket.count();
            double from = bucket.lower();
            double to = bucket.upper();
            boolean linear = h.usesCustomBuckets();
            if (linear) {
                if (from == Double.NEGATIVE_INFINITY && to > 0) {
                    from = 0;
                }
            } else if (from <= 0 && to >= 0) {
                linear = true;
                if (!h.hasNegativeBuckets() && h.hasPositiveBuckets()) {
                    from = 0;
                } else if (!h.hasPositiveBuckets() && h.hasNegativeBuckets()) {
                    to = 0;
                }
            }
            bucket = new Bucket(from, to, bucket.lowerInclusive(), bucket.upperInclusive(), bucket.count(), bucket.index());
            below.visit(bucket, rank, linear);
            upTo.visit(bucket, rank, linear);
            if (below.known && upTo.known) {
                break;
            }
            rank += bucket.count();
        }
        if (Double.isNaN(h.sum())) {
            for (Bucket rest : buckets.subList(next, buckets.size())) {
                count += rest.count();
            }
            if (count < h.count()) {
                annotations.add(Annotation.nanInFraction(metric, position));
            }
        } else {
            count = h.count();
        }
        return (upTo.within(count) - below.within(count)) / h.count();
    }

    /** The number of observations below a value, found by walking up the buckets. */
    private static final class Rank {
        private final double value;
        private double rank;
        private boolean known;

        Rank(double value) {
            this.value = value;
        }

        void visit(Bucket bucket, double below, boolean linear) {
            if (known) {
                return;
            }
            if (bucket.lower() >= value) {
                rank = below;
                known = true;
            } else if (bucket.upper() > value) {
                rank = linear && bucket.lower() == Double.NEGATIVE_INFINITY ? bucket.count()
                    : below + bucket.count() * bucket.fractionBelow(value, linear);
                known = true;
            }
        }

        double within(double count) {
            return !known || rank > count ? count : rank;
        }
    }
}
