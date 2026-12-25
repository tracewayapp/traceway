package com.tracewayapp.traceway.query.promql.histogram;

import com.tracewayapp.traceway.util.FloatText;

/** The checks a histogram has to pass before it is queried, with Prometheus' messages. */
final class Validation {
    static final String SPANS_MISMATCH = "histogram spans specify different number of buckets than provided";
    private static final String NEGATIVE_OFFSET = "histogram has a span whose offset is negative";
    private static final String INDEX_RANGE = "histogram has a span whose bucket index is out of range";
    private static final String NEGATIVE_BUCKET = "histogram has a bucket whose observation count is negative";

    private Validation() {}

    static HistogramException negativeOffset(int n, Span span) {
        return new HistogramException("span number " + (n + 1) + " with offset " + span.offset() + ": " + NEGATIVE_OFFSET);
    }

    static HistogramException spansMismatch(int need, int have) {
        return new HistogramException("spans need " + need + " buckets, have " + have + " buckets: " + SPANS_MISMATCH);
    }

    static void check(FloatHistogram h) {
        if (Bounds.isCustom(h.schema)) {
            prefixed("custom buckets: ", () -> checkCustom(h));
            if (h.zeroCount != 0) {
                throw new HistogramException("custom buckets: must have zero count of 0");
            }
            if (h.zeroThreshold != 0) {
                throw new HistogramException("custom buckets: must have zero threshold of 0");
            }
            if (h.negativeSpans.length > 0) {
                throw new HistogramException("custom buckets: must not have negative spans");
            }
            if (h.negativeBuckets.length > 0) {
                throw new HistogramException("custom buckets: must not have negative buckets");
            }
        } else if (Bounds.isExponential(h.schema)) {
            prefixed("positive side: ", () -> checkSpans(h.positiveSpans, h.positiveBuckets.length));
            prefixed("negative side: ", () -> checkSpans(h.negativeSpans, h.negativeBuckets.length));
            prefixed("negative side: ", () -> checkCounts(h.negativeBuckets));
            if (h.zeroCount < 0) {
                throw new HistogramException("zero bucket has observation count of " + FloatText.g(h.zeroCount) + ": " + NEGATIVE_BUCKET);
            }
            if (h.customValues.length > 0) {
                throw new HistogramException("histogram with exponential schema must not have custom bounds");
            }
        } else {
            throw new HistogramException("histogram has an invalid schema, which must be between -4 and 8 for exponential "
                + "buckets, or -53 for custom buckets, got schema " + h.schema);
        }
        if (h.count < 0) {
            throw new HistogramException("observation count is  " + FloatText.g(h.count) + ": histogram's observation count is negative");
        }
        prefixed("positive side: ", () -> checkCounts(h.positiveBuckets));
    }

    private static void prefixed(String prefix, Runnable check) {
        try {
            check.run();
        } catch (HistogramException e) {
            throw new HistogramException(prefix + e.getMessage());
        }
    }

    static void checkSpans(Span[] spans, int buckets) {
        int total = 0;
        long end = 0;
        for (int n = 0; n < spans.length; n++) {
            Span span = spans[n];
            if (n > 0 && span.offset() < 0) {
                throw negativeOffset(n, span);
            }
            if (n == 0 && span.offset() == Integer.MIN_VALUE) {
                throw new HistogramException("span number 1 starts at bucket index " + span.offset() + ": " + INDEX_RANGE);
            }
            total += span.length();
            end += (long) span.offset() + span.length();
            if (end - 1 > Integer.MAX_VALUE) {
                throw new HistogramException("span number " + (n + 1) + " ends at bucket index " + (end - 1) + ": " + INDEX_RANGE);
            }
        }
        if (total != buckets) {
            throw spansMismatch(total, buckets);
        }
    }

    private static void checkCounts(double[] buckets) {
        for (int i = 0; i < buckets.length; i++) {
            if (buckets[i] < 0) {
                throw new HistogramException(
                    "bucket number " + (i + 1) + " has observation count of " + FloatText.g(buckets[i]) + ": " + NEGATIVE_BUCKET);
            }
        }
    }

    private static void checkCustom(FloatHistogram h) {
        double previous = Double.NEGATIVE_INFINITY;
        double[] bounds = h.customValues;
        for (int i = 0; i < bounds.length; i++) {
            if (Double.isNaN(bounds[i])) {
                throw new HistogramException("histogram custom bounds must not be NaN");
            }
            if (i > 0 && bounds[i] <= previous) {
                throw new HistogramException("previous bound is " + FloatText.f(previous, 6) + " and current is "
                    + FloatText.f(bounds[i], 6) + ": histogram custom bounds must be in strictly increasing order");
            }
            previous = bounds[i];
        }
        if (previous == Double.POSITIVE_INFINITY) {
            throw new HistogramException("last +Inf bound must not be explicitly defined: histogram custom bounds must be finite");
        }
        int buckets = 0;
        int covered = 0;
        for (int n = 0; n < h.positiveSpans.length; n++) {
            Span span = h.positiveSpans[n];
            if (span.offset() < 0) {
                throw negativeOffset(n, span);
            }
            buckets += span.length();
            covered += span.length() + span.offset();
        }
        if (buckets != h.positiveBuckets.length) {
            throw spansMismatch(buckets, h.positiveBuckets.length);
        }
        if (bounds.length + 1 < covered) {
            throw new HistogramException("only " + bounds.length + " custom bounds defined which is insufficient to cover total "
                + "span length of " + covered + ": histogram custom bounds are too few");
        }
    }
}
