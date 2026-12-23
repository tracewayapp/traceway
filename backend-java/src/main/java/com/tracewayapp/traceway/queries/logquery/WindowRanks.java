package com.tracewayapp.traceway.queries.logquery;

import java.util.Arrays;

/**
 * Quantiles of a window that only moves forward. The leaves of a tree count the window's samples of each distinct value and
 * inner nodes count their children, so finding a rank takes logarithmic time.
 */
final class WindowRanks {
    private final Samples samples;
    /** Distinct and in order, NaN before all others. */
    private final double[] values;
    private final int[] counts;
    private int low;
    private int high;

    WindowRanks(Samples samples) {
        this.samples = samples;
        this.values = distinct(samples.values());
        int leaves = 1;
        while (leaves < values.length) {
            leaves *= 2;
        }
        this.counts = new int[2 * leaves];
    }

    private static boolean isLess(double a, double b) {
        return a < b || Double.isNaN(a) && !Double.isNaN(b);
    }

    private static double[] distinct(double[] all) {
        Arrays.sort(all);
        double[] distinct = new double[all.length];
        int size = 0;
        if (Double.isNaN(all[all.length - 1])) {
            distinct[size++] = Double.NaN;
        }
        for (double value : all) {
            if (!Double.isNaN(value) && (size == 0 || distinct[size - 1] != value)) {
                distinct[size++] = value;
            }
        }
        return Arrays.copyOf(distinct, size);
    }

    private void change(double value, int by) {
        int from = 0;
        int to = values.length;
        while (from < to) {
            int middle = (from + to) >>> 1;
            if (isLess(values[middle], value)) {
                from = middle + 1;
            } else {
                to = middle;
            }
        }
        for (int node = counts.length / 2 + from; node > 0; node /= 2) {
            counts[node] += by;
        }
    }

    private double at(int rank) {
        int node = 1;
        while (node < counts.length / 2) {
            node *= 2;
            if (rank >= counts[node]) {
                rank -= counts[node];
                node++;
            }
        }
        return values[node - counts.length / 2];
    }

    /** Of the samples from {@code from} up to but not including {@code to}; neither may move back. */
    double quantile(int from, int to, double quantile) {
        for (; low < Math.min(from, high); low++) {
            change(samples.value(low), -1);
        }
        low = from;
        for (high = Math.max(from, high); high < to; high++) {
            change(samples.value(high), 1);
        }
        double rank = quantile * (to - from - 1);
        int lower = (int) rank;
        double weight = rank - lower;
        return weight == 0 ? at(lower) : at(lower) * (1 - weight) + at(lower + 1) * weight;
    }
}
