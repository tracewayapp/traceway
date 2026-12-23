package com.tracewayapp.traceway.telemetry.read;

import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;

/** Percentiles over exact values, interpolated between the two around the position. */
public final class Percentiles {
    private Percentiles() {}

    static final double[] NONE = {};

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
    static final class Grouped<K> {
        private static final class Values {
            private double[] items = new double[16];
            private int size;

            void add(double value) {
                if (size == items.length) {
                    items = Arrays.copyOf(items, size * 2);
                }
                items[size++] = value;
            }

            double[] sorted() {
                double[] result = Arrays.copyOf(items, size);
                Arrays.sort(result);
                return result;
            }
        }

        private final Map<K, Values> values = new LinkedHashMap<>();

        void add(K key, double value) {
            values.computeIfAbsent(key, k -> new Values()).add(value);
        }

        Map<K, double[]> sorted() {
            Map<K, double[]> result = HashMap.newHashMap(values.size());
            values.forEach((key, items) -> result.put(key, items.sorted()));
            return result;
        }
    }

    /** The {@code duration} of every row, per value of its {@code name} column. */
    static Map<String, double[]> durationsByName(Sql query) {
        return query.read(rows -> {
            Row row = new Row(rows);
            Grouped<String> grouped = new Grouped<>();
            while (rows.next()) {
                grouped.add(row.text("name"), row.decimal("duration"));
            }
            return grouped.sorted();
        });
    }

    static double[] durations(Sql query) {
        return query.read(rows -> {
            Grouped<String> grouped = new Grouped<>();
            while (rows.next()) {
                grouped.add("", rows.getDouble(1));
            }
            return grouped.sorted().getOrDefault("", NONE);
        });
    }
}
