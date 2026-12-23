package com.tracewayapp.traceway.queries.promql.engine;

import com.tracewayapp.traceway.queries.promql.SpecialValues;
import com.tracewayapp.traceway.queries.promql.histogram.FloatHistogram;
import com.tracewayapp.traceway.queries.promql.histogram.ResetHint;
import com.tracewayapp.traceway.queries.promql.labels.Labels;
import com.tracewayapp.traceway.queries.promql.labels.Matcher;
import java.util.ArrayList;
import java.util.List;
import java.util.TreeMap;

/** An in-memory store that gives histograms the counter reset hints a Prometheus TSDB would. */
final class ScriptStorage implements SeriesSource {
    private static final long BLOCK = 24 * 3600 * 1000;

    record Stored(long time, double value, FloatHistogram histogram, long start) {}

    private final TreeMap<Labels, List<Stored>> series = new TreeMap<>();

    ScriptStorage copy() {
        ScriptStorage copy = new ScriptStorage();
        series.forEach((metric, samples) -> copy.series.put(metric, new ArrayList<>(samples)));
        return copy;
    }

    void append(Labels metric, long time, double value, FloatHistogram histogram, long start) {
        List<Stored> samples = series.computeIfAbsent(metric, m -> new ArrayList<>());
        Stored previous = samples.isEmpty() ? null : samples.getLast();
        if (previous != null && previous.time >= time) {
            throw new IllegalStateException("out of order sample for " + metric);
        }
        FloatHistogram stored = histogram == null ? null
            : histogram.withHint(hint(histogram, previous, time));
        samples.add(new Stored(time, value, stored, start));
    }

    private static ResetHint hint(FloatHistogram h, Stored previous, long time) {
        if (h.hint() == ResetHint.GAUGE) {
            return ResetHint.GAUGE;
        }
        boolean continues = previous != null && previous.histogram != null && previous.histogram.hint() != ResetHint.GAUGE
            && previous.time / BLOCK == time / BLOCK && h.hint() != ResetHint.RESET && continues(previous.histogram, h);
        return continues ? ResetHint.NOT_RESET : ResetHint.UNKNOWN;
    }

    private static boolean continues(FloatHistogram previous, FloatHistogram h) {
        if (SpecialValues.isStale(h.sum())) {
            return true;
        }
        return !SpecialValues.isStale(previous.sum()) && h.schema() == previous.schema()
            && h.zeroThreshold() == previous.zeroThreshold() && !h.withHint(ResetHint.UNKNOWN).detectReset(previous);
    }

    @Override
    public List<StoredSeries> select(SelectHints hints, List<Matcher> matchers, Annotations annotations) {
        List<StoredSeries> found = new ArrayList<>();
        series.forEach((metric, all) -> {
            if (!matchers.stream().allMatch(m -> m.matches(metric.get(m.name())))) {
                return;
            }
            List<Stored> samples = all.stream().filter(s -> s.time >= hints.start() && s.time <= hints.end()).toList();
            if (samples.isEmpty()) {
                return;
            }
            boolean histograms = samples.stream().anyMatch(s -> s.histogram != null);
            found.add(new StoredSeries(metric,
                samples.stream().mapToLong(Stored::time).toArray(),
                samples.stream().mapToDouble(Stored::value).toArray(),
                histograms ? samples.stream().map(s -> s.histogram == null ? null : s.histogram.copy()).toArray(FloatHistogram[]::new) : null,
                samples.stream().mapToLong(Stored::start).toArray()));
        });
        return found;
    }
}
