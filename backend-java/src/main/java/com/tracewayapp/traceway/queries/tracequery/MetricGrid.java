package com.tracewayapp.traceway.queries.tracequery;

import com.tracewayapp.traceway.queries.QueryError;
import com.tracewayapp.traceway.queries.text.GoStrings;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/** What was observed per series and sample time. */
final class MetricGrid {
    record Row(List<SpanLabel> labels, Map<Integer, Cell> cells) {}

    private final TraceLimits limits;
    private final int points;
    private final int fanout;
    private final Map<String, Row> rows = new TreeMap<>(GoStrings::compare);
    private long labelBytes;

    /** @param fanout how many series each row becomes, one per quantile */
    MetricGrid(TraceLimits limits, int points, int fanout) {
        this.limits = limits;
        this.points = points;
        this.fanout = fanout;
    }

    /** By the key of the labels, in the order series are answered. */
    Map<String, Row> rows() {
        return rows;
    }

    /** Throws {@link QueryError} once the result would be too large, counting the zeros filled in later. */
    Cell cell(List<SpanLabel> labels, int point) {
        String key = SpanLabel.key(labels);
        Row row = rows.get(key);
        if (row == null) {
            reserve(key);
            row = new Row(labels, new HashMap<>());
            rows.put(key, row);
        }
        return row.cells.computeIfAbsent(point, _ -> new Cell());
    }

    private void reserve(String key) {
        long series = (rows.size() + 1L) * fanout;
        if (series > limits.series()) {
            throw QueryError.execution("the query produced more than " + limits.series() + " series; group by fewer attributes");
        }
        if (series > limits.points() / points) {
            throw QueryError.execution("the query exceeds " + limits.points()
                + " total points; increase the step or group by fewer attributes");
        }
        labelBytes += (long) GoStrings.utf8Length(key) * fanout;
        if (labelBytes > limits.labelBytes()) {
            throw QueryError.execution("metric labels exceed " + limits.labelBytes() + " bytes");
        }
    }

    /** The spans of one series around one sample time. */
    static final class Cell {
        private long count;
        private double sum;
        private double mean;
        private double min = Double.NaN;
        private double max = Double.NaN;
        private double[] values = {};

        /** Counts a span without measuring it. */
        void count() {
            count++;
        }

        private static double[] with(double[] values, int size, double value) {
            double[] grown = size < values.length ? values : Arrays.copyOf(values, Math.max(8, size * 2));
            grown[size] = value;
            return grown;
        }

        void measure(double value, boolean keepValue) {
            if (keepValue) {
                values = with(values, (int) count, value);
            }
            count++;
            sum += value;
            mean = ValueMath.updatedMean(mean, value, count);
            min = Double.isNaN(min) || value < min ? value : min;
            max = Double.isNaN(max) || value > max ? value : max;
        }

        long spans() {
            return count;
        }

        double sum() {
            return sum;
        }

        double mean() {
            return mean;
        }

        double min() {
            return min;
        }

        double max() {
            return max;
        }

        /** The kept values in ascending order. */
        double[] sorted() {
            double[] sorted = Arrays.copyOf(values, (int) count);
            Arrays.sort(sorted);
            return sorted;
        }
    }
}
