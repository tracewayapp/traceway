package com.tracewayapp.traceway.queries.logquery;

import java.util.HashMap;
import java.util.Map;

/**
 * Sums, extremes and variances of windows over one series. It halves the series like a tree and keeps the summary of every
 * complete half. Subtracting a prefix instead would let a large value that left the window round away a small one inside it.
 */
final class WindowStats {
    private static final int LEAF = 128;

    record Summary(double count, double sum, double min, double max, double mean, double variance) {
        /** The deviation from the mean is zero for a finite value and undefined for NaN or infinity. */
        static Summary of(double value) {
            return new Summary(1, value, value, value, value, value - value);
        }

        /** Factors are weighted before they are multiplied, so large values need neither a finite sum nor a sum of squares. */
        Summary merge(Summary other) {
            double total = count + other.count;
            double p = count / total;
            double q = other.count / total;
            double delta = other.mean - mean;
            double merged = Double.isInfinite(delta) || Double.isNaN(delta) ? mean * p + other.mean * q : mean + delta * q;
            return new Summary(total, sum + other.sum,
                Double.isNaN(min) || other.min < min ? other.min : min,
                Double.isNaN(max) || other.max > max ? other.max : max,
                merged, variance * p + other.variance * q + delta * p * (delta * q));
        }
    }

    private final Samples samples;
    private final Map<Integer, Summary> complete = new HashMap<>();

    WindowStats(Samples samples) {
        this.samples = samples;
    }

    /** Of the samples from {@code low} up to but not including {@code high}, at least one. */
    Summary of(int low, int high) {
        return of(0, samples.size(), low, high, 1);
    }

    private Summary of(int start, int end, int low, int high, int node) {
        if (high - low <= LEAF) {
            Summary summary = Summary.of(samples.value(low));
            for (int i = low + 1; i < high; i++) {
                summary = summary.merge(Summary.of(samples.value(i)));
            }
            return summary;
        }
        boolean isComplete = low == start && high == end;
        Summary known = isComplete ? complete.get(node) : null;
        if (known != null) {
            return known;
        }
        int middle = start + (end - start) / 2;
        if (high <= middle) {
            return of(start, middle, low, high, node * 2);
        }
        if (low >= middle) {
            return of(middle, end, low, high, node * 2 + 1);
        }
        Summary summary = of(start, middle, low, middle, node * 2).merge(of(middle, end, middle, high, node * 2 + 1));
        if (isComplete) {
            complete.put(node, summary);
        }
        return summary;
    }
}
