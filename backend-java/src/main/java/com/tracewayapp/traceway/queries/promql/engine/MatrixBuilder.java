package com.tracewayapp.traceway.queries.promql.engine;

import com.tracewayapp.traceway.queries.promql.histogram.FloatHistogram;
import com.tracewayapp.traceway.queries.promql.labels.Labels;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Collects the vectors of successive times into series. */
final class MatrixBuilder {
    private final Map<Labels, Series> series = new LinkedHashMap<>();
    private final int steps;

    MatrixBuilder(int steps) {
        this.steps = steps;
    }

    void add(Sample sample, long time) {
        Series target = series.computeIfAbsent(sample.metric(), metric -> new Series(metric, sample.dropName()));
        if (target.endsAt(time)) {
            throw QueryException.execution(QueryContext.DUPLICATE_LABELS);
        }
        target.add(time, sample.value(), sample.histogram(), steps);
    }

    List<Series> build() {
        return new ArrayList<>(series.values());
    }

    /** Joins series that got the same labels, which may not have samples at the same time. */
    static List<Series> merge(List<Series> matrix) {
        Map<Labels, List<Series>> byLabels = new LinkedHashMap<>();
        for (Series s : matrix) {
            byLabels.computeIfAbsent(s.metric(), m -> new ArrayList<>(1)).add(s);
        }
        if (byLabels.size() == matrix.size()) {
            return matrix;
        }
        List<Series> merged = new ArrayList<>(byLabels.size());
        byLabels.values().forEach(same -> merged.add(same.size() == 1 ? same.getFirst() : join(same)));
        return merged;
    }

    private record Item(long time, double value, FloatHistogram histogram) {}

    private static Series join(List<Series> parts) {
        List<Item> items = new ArrayList<>();
        for (Series part : parts) {
            for (int i = 0; i < part.floats().size(); i++) {
                items.add(new Item(part.floats().time(i), part.floats().value(i), null));
            }
            for (int i = 0; i < part.histograms().size(); i++) {
                items.add(new Item(part.histograms().time(i), 0, part.histograms().value(i)));
            }
        }
        items.sort((a, b) -> Long.compare(a.time, b.time));
        Series joined = new Series(parts.getFirst().metric(), parts.getFirst().dropName());
        for (Item item : items) {
            if (joined.endsAt(item.time)) {
                throw QueryException.execution(QueryContext.DUPLICATE_LABELS);
            }
            joined.add(item.time, item.value, item.histogram, items.size());
        }
        return joined;
    }
}
