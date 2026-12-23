package com.tracewayapp.traceway.queries.promquery;

import com.tracewayapp.traceway.queries.promql.engine.Interruption;
import com.tracewayapp.traceway.queries.promql.labels.Labels;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Joins stored series that show the same label set, which the engine refuses: tag sets that differ only by an empty value,
 * or by two tags whose names escape to one label. Prometheus would have stored them as one series. Counters and histograms
 * are running totals, so their increases are added up; gauges are interleaved. The time it takes grows with the samples,
 * not with samples times series.
 */
final class SeriesJoin {
    private SeriesJoin() {}

    private record Key(Labels labels, boolean distribution) {}

    static List<SelectedMetric> join(
        List<SelectedMetric> all, PointRead.Pick pick, boolean requireDistinctCounters, Interruption interruption
    ) {
        Map<Key, List<SelectedMetric>> groups = LinkedHashMap.newLinkedHashMap(all.size());
        for (SelectedMetric series : all) {
            groups.computeIfAbsent(new Key(series.labels(), series instanceof SelectedMetric.Distribution), k -> new ArrayList<>(1))
                .add(series);
        }
        if (groups.size() == all.size()) {
            return all;
        }
        List<SelectedMetric> out = new ArrayList<>(groups.size());
        for (List<SelectedMetric> group : groups.values()) {
            interruption.check("query execution");
            out.add(group.size() == 1 ? group.getFirst() : join(group, pick, requireDistinctCounters));
        }
        return out;
    }

    private static SelectedMetric join(List<SelectedMetric> group, PointRead.Pick pick, boolean requireDistinctCounters) {
        Labels labels = group.getFirst().labels();
        if (group.getFirst() instanceof SelectedMetric.Distribution) {
            List<SelectedMetric.Interval> intervals = new ArrayList<>();
            group.forEach(s -> intervals.addAll(((SelectedMetric.Distribution) s).intervals()));
            return new SelectedMetric.Distribution(labels, intervals);
        }
        List<SelectedMetric.Points> points = group.stream().map(s -> (SelectedMetric.Points) s).toList();
        if (!points.getFirst().counter()) {
            return interleave(labels, points, pick);
        }
        if (requireDistinctCounters) {
            throw new IllegalArgumentException(
                "multiple counters map to the same PromQL labels; use distinct, nonempty labels for each counter");
        }
        return sum(labels, points);
    }

    /**
     * A counter that resets starts again from zero, so its increase across the reset is its new value. Adding up the raw
     * values would let the growth of another counter hide the drop, and rate() would miss the reset.
     */
    private static SelectedMetric.Points sum(Labels labels, List<SelectedMetric.Points> counters) {
        Samples increases = new Samples(counters);
        for (SelectedMetric.Points counter : counters) {
            double previous = 0;
            for (int i = 0; i < counter.times().length; i++) {
                double value = counter.values()[i];
                increases.add(counter.times()[i], i > 0 && value < previous ? value : value - previous);
                previous = value;
            }
        }
        double[] running = {0};
        return increases.combine(labels, true, (from, to, values) -> {
            for (int i = from; i < to; i++) {
                running[0] += values[i];
            }
            return running[0];
        });
    }

    private static SelectedMetric.Points interleave(Labels labels, List<SelectedMetric.Points> gauges, PointRead.Pick pick) {
        Samples samples = new Samples(gauges);
        for (SelectedMetric.Points gauge : gauges) {
            for (int i = 0; i < gauge.times().length; i++) {
                samples.add(gauge.times()[i], gauge.values()[i]);
            }
        }
        return samples.combine(labels, false, (from, to, values) -> {
            double combined = values[from];
            for (int i = from + 1; i < to; i++) {
                combined = switch (pick) {
                    case MAX -> Math.max(combined, values[i]);
                    case MIN -> Math.min(combined, values[i]);
                    case AVERAGE -> combined + values[i];
                };
            }
            return pick == PointRead.Pick.AVERAGE ? combined / (to - from) : combined;
        });
    }

    /** Samples of several series put in time order, each keeping its place among those of the same time. */
    private static final class Samples {
        interface Combiner {
            double combine(int from, int to, double[] values);
        }

        private final long[] times;
        private final double[] values;
        private int size;

        Samples(List<SelectedMetric.Points> series) {
            int n = series.stream().mapToInt(s -> s.times().length).sum();
            times = new long[n];
            values = new double[n];
        }

        void add(long time, double value) {
            times[size] = time;
            values[size++] = value;
        }

        SelectedMetric.Points combine(Labels labels, boolean counter, Combiner combiner) {
            Integer[] order = new Integer[size];
            Arrays.setAll(order, i -> i);
            Arrays.sort(order, Comparator.comparingLong(i -> times[i]));
            double[] sorted = new double[size];
            Arrays.setAll(sorted, i -> values[order[i]]);
            long[] outTimes = new long[size];
            double[] outValues = new double[size];
            int n = 0;
            for (int from = 0, to; from < size; from = to) {
                long time = times[order[from]];
                to = from + 1;
                while (to < size && times[order[to]] == time) {
                    to++;
                }
                outTimes[n] = time;
                outValues[n++] = combiner.combine(from, to, sorted);
            }
            return new SelectedMetric.Points(labels, Arrays.copyOf(outTimes, n), Arrays.copyOf(outValues, n), counter);
        }
    }
}
