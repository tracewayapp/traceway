package com.tracewayapp.traceway.queries.promql.engine;

import com.tracewayapp.traceway.queries.promql.histogram.FloatHistogram;
import com.tracewayapp.traceway.queries.promql.histogram.ResetHint;
import com.tracewayapp.traceway.queries.promql.histogram.Span;
import com.tracewayapp.traceway.queries.promql.labels.Labels;
import com.tracewayapp.traceway.queries.promql.labels.LabelsBuilder;
import com.tracewayapp.traceway.queries.text.GoFloat;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.TreeMap;

/** Builds native histograms with custom buckets from the series of classic ones, as {@code load_with_nhcb} asks. */
final class ClassicToNative {
    private static final int CUSTOM_BUCKETS = -53;

    private static final class Parts {
        final TreeMap<Double, Double> buckets = new TreeMap<>();
        Double count;
        double sum;

        FloatHistogram convert() {
            double total = count == null ? buckets.lastEntry().getValue() : count;
            buckets.putIfAbsent(Double.POSITIVE_INFINITY, total);
            double[] values = new double[buckets.size()];
            double[] bounds = new double[buckets.size() - 1];
            double previous = 0;
            int i = 0;
            for (Map.Entry<Double, Double> bucket : buckets.entrySet()) {
                values[i] = bucket.getValue() - previous;
                previous = bucket.getValue();
                if (i < bounds.length) {
                    bounds[i] = bucket.getKey();
                }
                i++;
            }
            FloatHistogram h = new FloatHistogram(ResetHint.UNKNOWN, CUSTOM_BUCKETS, 0, 0, total, sum,
                new Span[] {new Span(0, values.length)}, values, new Span[0], new double[0], bounds);
            return h.compact(total == Math.rint(total) ? 2 : 0);
        }
    }

    private final Map<Labels, TreeMap<Long, Parts>> histograms = new LinkedHashMap<>();

    void add(Labels metric, long time, double value) {
        String name = metric.metricName();
        int suffix = name.lastIndexOf('_');
        if (suffix < 0) {
            return;
        }
        String kind = name.substring(suffix);
        if (!kind.equals("_bucket") && !kind.equals("_sum") && !kind.equals("_count")) {
            return;
        }
        Double bound = null;
        if (kind.equals("_bucket")) {
            bound = GoFloat.tryParse(metric.get("le"));
            if (bound == null || bound.isNaN()) {
                return;
            }
        }
        Labels base = new LabelsBuilder(metric).set("__name__", name.substring(0, suffix)).delete("le").build();
        Parts parts = histograms.computeIfAbsent(base, b -> new TreeMap<>()).computeIfAbsent(time, t -> new Parts());
        switch (kind) {
            case "_bucket" -> parts.buckets.put(bound, value);
            case "_sum" -> parts.sum = value;
            default -> parts.count = value;
        }
    }

    void appendTo(ScriptStorage storage) {
        histograms.forEach((metric, byTime) ->
            byTime.forEach((time, parts) -> storage.append(metric, time, 0, parts.convert(), 0)));
    }
}
