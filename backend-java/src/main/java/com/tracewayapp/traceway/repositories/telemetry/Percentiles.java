package com.tracewayapp.traceway.repositories.telemetry;

import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;

/** Percentiles over exact values, interpolated between the two around the position. */
public final class Percentiles {
    private Percentiles() {}

    /** 0 without values. */
    public static double of(double[] sorted, double quantile) {
        if (sorted.length == 0) {
            return 0;
        }
        double index = quantile * (sorted.length - 1);
        int lower = (int) index;
        double fraction = index - lower;
        return lower + 1 >= sorted.length ? sorted[lower] : sorted[lower] * (1 - fraction) + sorted[lower + 1] * fraction;
    }

    /** Values collected per key and sorted once, for a query that answers every group's percentiles in one read. */
    public static final class Grouped<K> {
        private static final class Values {
            private double[] items = new double[16];
            private int size;

            public void add(double value) {
                if (size == items.length) {
                    items = Arrays.copyOf(items, size * 2);
                }
                items[size++] = value;
            }

            public double[] sorted() {
                double[] result = Arrays.copyOf(items, size);
                Arrays.sort(result);
                return result;
            }
        }

        private final Map<K, Values> values = new LinkedHashMap<>();

        public void add(K key, double value) {
            values.computeIfAbsent(key, k -> new Values()).add(value);
        }

        public Map<K, double[]> sorted() {
            Map<K, double[]> result = HashMap.newHashMap(values.size());
            values.forEach((key, items) -> result.put(key, items.sorted()));
            return result;
        }
    }
}
