package com.tracewayapp.traceway.query.promquery;

import com.tracewayapp.traceway.models.telemetry.histogram.Histogram;
import com.tracewayapp.traceway.query.promql.engine.Interruption;
import com.tracewayapp.traceway.repositories.telemetry.MetricStore;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.DoubleSummaryStatistics;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.UUID;
import java.util.stream.IntStream;

/** A store over rows in memory with the filter semantics of the real ones, which records what was read. */
class MemoryMetricStore implements MetricStore {
    record HistogramRow(String name, Map<String, String> tags, Instant at, Histogram histogram) {}

    final List<PointSeries> points = new ArrayList<>();
    final List<HistogramRow> histograms = new ArrayList<>();
    final List<PointRead> pointReads = new ArrayList<>();
    final List<HistogramRead> histogramReads = new ArrayList<>();
    final List<Instant> oldestAsked = new ArrayList<>();
    /** The finest resolution samples are served at. */
    Resolution kept = Resolution.RAW;
    /** Caps the groups a histogram read may return, 0 for none. */
    int maxGroups;
    /** Lists only metrics with a sample in the range. */
    boolean timedNames;

    MemoryMetricStore with(PointSeries... series) {
        points.addAll(List.of(series));
        return this;
    }

    @Override
    public List<String> pointMetrics(UUID projectId, Instant from, Instant to, Interruption interruption) {
        Set<String> names = new TreeSet<>();
        for (PointSeries series : points) {
            if (!timedNames || Arrays.stream(series.times()).anyMatch(t -> t >= from.toEpochMilli() && t <= to.toEpochMilli())) {
                names.add(series.name());
            }
        }
        return List.copyOf(names);
    }

    @Override
    public List<PointSeries> points(UUID projectId, PointRead read, Interruption interruption) {
        pointReads.add(read);
        List<PointSeries> out = new ArrayList<>();
        int total = 0;
        for (PointSeries series : points) {
            if (!read.names().contains(series.name()) || !read.filters().stream().allMatch(f -> matches(f, series.tags()))) {
                continue;
            }
            if (read.seriesOnly()) {
                if (read.maxSamples() > 0 && out.size() > read.maxSamples()) {
                    break;
                }
                out.add(new PointSeries(series.name(), series.tags(), new long[0], new double[0]));
                continue;
            }
            PointSeries selected = select(series, read);
            total += selected.times().length;
            if (read.maxSamples() > 0 && total > read.maxSamples()) {
                throw new PointRead.TooManySamples();
            }
            if (selected.times().length > 0) {
                out.add(selected);
            }
        }
        return out;
    }

    private static boolean matches(PointRead.TagFilter filter, Map<String, String> tags) {
        return tags.entrySet().stream().anyMatch(t -> t.getValue().equals(filter.value())
            && t.getKey().matches(filter.key().replace(".", "\\.").replace('_', '.')));
    }

    private static PointSeries select(PointSeries series, PointRead read) {
        int[] inside = IntStream.range(0, series.times().length)
            .filter(i -> series.times()[i] >= read.from().toEpochMilli() && series.times()[i] <= read.to().toEpochMilli()).toArray();
        long step = read.resolution().millis();
        if (step == 0) {
            return new PointSeries(series.name(), series.tags(), Arrays.stream(inside).mapToLong(i -> series.times()[i]).toArray(),
                Arrays.stream(inside).mapToDouble(i -> series.values()[i]).toArray());
        }
        TreeMap<Long, DoubleSummaryStatistics> buckets = new TreeMap<>();
        for (int i : inside) {
            buckets.computeIfAbsent(series.times()[i] / step * step, t -> new DoubleSummaryStatistics()).accept(series.values()[i]);
        }
        return new PointSeries(series.name(), series.tags(), buckets.keySet().stream().mapToLong(t -> t).toArray(),
            buckets.values().stream().mapToDouble(s -> read.value(series.name(), s.getAverage(), s.getMin(), s.getMax())).toArray());
    }

    @Override
    public Resolution resolution(Instant oldest, Resolution wanted) {
        oldestAsked.add(oldest);
        return kept.compareTo(wanted) > 0 ? kept : wanted;
    }

    @Override
    public List<HistogramMetric> histogramMetrics(UUID projectId, Instant from, Instant to, Interruption interruption) {
        Map<String, Set<String>> keys = new LinkedHashMap<>();
        histograms.forEach(h -> keys.computeIfAbsent(h.name(), n -> new TreeSet<>()).addAll(h.tags().keySet()));
        return keys.entrySet().stream().map(e -> new HistogramMetric(e.getKey(), List.copyOf(e.getValue()))).toList();
    }

    @Override
    public HistogramGroups histograms(UUID projectId, HistogramRead read, Interruption interruption) {
        histogramReads.add(read);
        HistogramCollector collector = new HistogramCollector(read.intervalMinutes(), read.groupBy(),
            maxGroups > 0 ? Math.min(maxGroups, read.maxGroups()) : read.maxGroups());
        for (HistogramRow row : histograms) {
            List<String> values = read.groupBy().stream().map(k -> row.tags().getOrDefault(k, "")).toList();
            if (row.name().equals(read.name()) && !row.at().isBefore(read.from()) && !row.at().isAfter(read.to())
                && read.matchers().stream().allMatch(m -> m.matches(row.tags().getOrDefault(m.name(), "")))
                && read.keep().test(row.tags())) {
                collector.add(row.at().getEpochSecond(), values, row.histogram(), 60);
            }
        }
        return collector.result();
    }
}
