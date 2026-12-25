package com.tracewayapp.traceway.query.promquery;

import com.tracewayapp.traceway.models.telemetry.histogram.Histogram;
import com.tracewayapp.traceway.query.promql.engine.Annotation;
import com.tracewayapp.traceway.query.promql.engine.Annotations;
import com.tracewayapp.traceway.query.promql.engine.Interruption;
import com.tracewayapp.traceway.query.promql.engine.SelectHints;
import com.tracewayapp.traceway.query.promql.engine.SeriesSource;
import com.tracewayapp.traceway.query.promql.engine.StoredSeries;
import com.tracewayapp.traceway.query.promql.histogram.FloatHistogram;
import com.tracewayapp.traceway.query.promql.labels.Labels;
import com.tracewayapp.traceway.query.promql.labels.LabelsBuilder;
import com.tracewayapp.traceway.query.promql.labels.Matcher;
import com.tracewayapp.traceway.query.text.ByteText;
import com.tracewayapp.traceway.repositories.telemetry.MetricStore;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;
import java.util.function.Predicate;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/** The metrics of one project as the series of one query, within the query's read budget. */
final class MetricSource implements SeriesSource {
    /**
     * @param resolution of the samples read
     * @param start the oldest and {@code end} the newest time the query reads, in Unix milliseconds
     */
    record Scope(
        UUID projectId, Resolution resolution, long start, long end, Set<String> counters, boolean requireDistinctCounters,
        MetricNames names
    ) {}

    /** The widest a histogram read may be; ClickHouse cuts rows off past it without saying so. */
    private static final int MAX_INTERVALS_PER_GROUP = 2000;

    private final MetricStore store;
    private final ReadLimits limits;
    private final Scope scope;
    private final Interruption interruption;
    /** Samples the query may still read. */
    private int budget;
    private Instant pointMetricsFrom;
    private List<String> pointMetrics;
    private List<HistogramMetric> histogramMetrics;

    MetricSource(MetricStore store, ReadLimits limits, Scope scope, Interruption interruption) {
        this.store = store;
        this.limits = limits;
        this.scope = scope;
        this.interruption = interruption;
        this.budget = limits.samples();
    }

    /** The metrics a selector names. */
    private record Metrics(List<String> points, List<HistogramMetric> histograms) {}

    @Override
    public List<StoredSeries> select(SelectHints hints, List<Matcher> matchers, Annotations annotations) {
        PointRead.Pick pick = switch (hints.function()) {
            case "max_over_time" -> PointRead.Pick.MAX;
            case "min_over_time" -> PointRead.Pick.MIN;
            default -> PointRead.Pick.AVERAGE;
        };
        Instant from = Instant.ofEpochMilli(hints.start());
        Instant to = Instant.ofEpochMilli(hints.end());
        // A read of samples reaches a step before the range, so a metric whose only samples are there is looked for there.
        Metrics metrics = metrics(matchers, Instant.ofEpochMilli(scope.start() - scope.resolution().millis()));
        int count = metrics.points().size() + metrics.histograms().size();
        if (count > ReadLimits.METRICS_PER_SELECTOR) {
            throw new ReadLimits.Exceeded("the selector " + text(matchers) + " matches " + count + " metrics; select at most "
                + ReadLimits.METRICS_PER_SELECTOR + " by naming the metric");
        }
        List<Matcher> labelMatchers = labelMatchers(matchers);
        List<SelectedMetric> selected = new ArrayList<>();
        if (!metrics.points().isEmpty()) {
            selected.addAll(points(metrics.points(), from, to, pick, labelMatchers));
        }
        for (HistogramMetric metric : metrics.histograms()) {
            selected.addAll(distributions(metric, from, to, labelMatchers, annotations));
        }
        selected = SeriesJoin.join(selected, pick, scope.requireDistinctCounters(), interruption);
        if (selected.size() > ReadLimits.SERIES_PER_SELECTOR) {
            throw new ReadLimits.Exceeded("the selector " + text(matchers) + " matches more than "
                + ReadLimits.SERIES_PER_SELECTOR + " series; add label matchers");
        }
        List<StoredSeries> series = new ArrayList<>(selected.size());
        for (SelectedMetric metric : selected) {
            series.add(switch (metric) {
                case SelectedMetric.Points p -> new StoredSeries(p.labels(), p.times(), p.values());
                case SelectedMetric.Distribution d -> runningTotal(d);
            });
        }
        return series;
    }

    /** Which series exist, sorted and without samples, at most as many as a metadata answer may hold. */
    List<Labels> labels(List<Matcher> matchers, Annotations annotations) {
        Instant from = Instant.ofEpochMilli(scope.start());
        Instant to = Instant.ofEpochMilli(scope.end());
        Metrics metrics = metrics(matchers, from);
        List<Matcher> labelMatchers = labelMatchers(matchers);
        int max = limits.metadataSeries();
        List<Labels> found = new ArrayList<>();
        boolean cut = false;
        if (!metrics.points().isEmpty()) {
            List<PointSeries> rows = store.points(scope.projectId(), new PointRead(metrics.points(), from, to, Resolution.DAY,
                filters(labelMatchers), Set.of(), PointRead.Pick.AVERAGE, max + 1, true), interruption);
            // Only equality matchers reach the store, so the series it stopped at may miss some that match the others.
            cut = rows.size() > max;
            rows.stream().map(r -> labels(r.name(), r.tags())).filter(matching(labelMatchers)).forEach(found::add);
        }
        for (HistogramMetric metric : metrics.histograms()) {
            // One interval over the whole range, as only the groups are needed.
            int minutes = (int) Math.max((scope.end() - scope.start()) / 60_000 + 1, 1);
            groups(metric, from, to, minutes, max, labelMatchers, annotations).stream()
                .map(g -> labels(metric.name(), g.tags())).forEach(found::add);
        }
        found.sort(Comparator.naturalOrder());
        if (found.size() > max) {
            annotations.add(Annotation.unpositioned(
                "PromQL warning: more than " + max + " series match; the answer covers the first " + max));
            return found.subList(0, max);
        }
        if (cut) {
            annotations.add(Annotation.unpositioned("PromQL warning: the lookup stopped after " + max
                + " series, before every label matcher was applied; matching series past them may be missing"));
        }
        return found;
    }

    private static List<Matcher> labelMatchers(List<Matcher> matchers) {
        return matchers.stream().filter(m -> !m.name().equals(Labels.METRIC_NAME)).toList();
    }

    private static String text(List<Matcher> matchers) {
        return matchers.stream().map(Matcher::toString).collect(Collectors.joining(", ", "{", "}"));
    }

    private Metrics metrics(List<Matcher> matchers, Instant pointsFrom) {
        if (pointMetrics == null || !pointMetricsFrom.equals(pointsFrom)) {
            pointMetrics = store.pointMetrics(scope.projectId(), pointsFrom, Instant.ofEpochMilli(scope.end()), interruption);
            pointMetricsFrom = pointsFrom;
        }
        if (histogramMetrics == null) {
            histogramMetrics = store.histogramMetrics(scope.projectId(), Instant.ofEpochMilli(scope.start()),
                Instant.ofEpochMilli(scope.end()), interruption);
        }
        Set<String> distributions = histogramMetrics.stream().map(HistogramMetric::name).collect(Collectors.toSet());
        List<Matcher> names = matchers.stream().filter(m -> m.name().equals(Labels.METRIC_NAME)).toList();
        // A name stored exactly as written is the only one it selects, so a.b is not read along with a stored a_b.
        Set<String> stored = Stream.concat(pointMetrics.stream(), distributions.stream()).collect(Collectors.toSet());
        String exact = names.stream().filter(m -> m.type() == Matcher.Type.EQUAL && stored.contains(m.value()))
            .map(Matcher::value).reduce("", (first, last) -> last);
        Predicate<String> accepted = name ->
            (exact.isEmpty() || name.equals(exact)) && names.stream().allMatch(m -> MetricNames.accepts(m, name));
        // A name stored both ways (points of a release before histograms) is read as the distribution.
        return new Metrics(pointMetrics.stream().filter(n -> !distributions.contains(n)).filter(accepted).toList(),
            histogramMetrics.stream().filter(m -> accepted.test(m.name())).toList());
    }

    private static List<PointRead.TagFilter> filters(List<Matcher> matchers) {
        return matchers.stream().filter(m -> m.type() == Matcher.Type.EQUAL && !m.value().isEmpty())
            .map(m -> new PointRead.TagFilter(m.name(), m.value())).toList();
    }

    private static Predicate<Labels> matching(List<Matcher> matchers) {
        return labels -> matchers.stream().allMatch(m -> m.matches(labels.get(m.name())));
    }

    /**
     * A bucket stands for the state at its end (the largest value of a counter is its last), so its sample is stamped there:
     * at any time only whole buckets are visible, and rate() over them is not skewed by a partial one.
     */
    private List<SelectedMetric> points(List<String> names, Instant from, Instant to, PointRead.Pick pick, List<Matcher> matchers) {
        if (budget <= 0) {
            throw limits.tooManySamples();
        }
        long shift = scope.resolution().millis();
        List<PointSeries> rows;
        try {
            rows = store.points(scope.projectId(), new PointRead(names, from.minusMillis(shift), to, scope.resolution(),
                filters(matchers), scope.counters(), pick, budget, false), interruption);
        } catch (PointRead.TooManySamples e) {
            throw limits.tooManySamples();
        }
        Predicate<Labels> matching = matching(matchers);
        List<SelectedMetric> series = new ArrayList<>(rows.size());
        for (PointSeries row : rows) {
            // Every sample read is charged, those of series the matchers drop too.
            budget -= row.times().length;
            Labels labels = labels(row.name(), row.tags());
            if (matching.test(labels)) {
                long[] times = row.times();
                if (shift > 0) {
                    times = Arrays.stream(times).map(t -> t + shift).toArray();
                }
                series.add(new SelectedMetric.Points(labels, times, row.values(), scope.counters().contains(row.name())));
            }
        }
        return series;
    }

    /**
     * A distribution as a native histogram: the stored histograms per minute, which {@link #runningTotal} adds up from the
     * start of the read, so the series is a counter that rate() and histogram_quantile() read as usual. As with any counter
     * its absolute value means nothing.
     */
    private List<SelectedMetric> distributions(
        HistogramMetric metric, Instant from, Instant to, List<Matcher> matchers, Annotations annotations
    ) {
        long range = to.toEpochMilli() - from.toEpochMilli();
        int minutes = Math.max(scope.resolution().seconds() / 60, 1);
        int perGroup = intervals(range, minutes);
        while (perGroup > MAX_INTERVALS_PER_GROUP) {
            minutes = (int) Math.max((long) minutes * perGroup / MAX_INTERVALS_PER_GROUP, minutes + 1L);
            perGroup = intervals(range, minutes);
        }
        // Every group holds a histogram per interval, so what is left of the budget bounds the groups before they are read.
        int maxGroups = Math.min(ReadLimits.SERIES_PER_SELECTOR, budget / perGroup);
        if (maxGroups <= 0) {
            throw limits.tooManySamples();
        }
        long interval = minutes * 60_000L;
        Instant readFrom = from.minusMillis(interval);
        List<SelectedMetric> series = new ArrayList<>();
        int read = 0;
        for (HistogramGroups.Group group : groups(metric, readFrom, to, minutes, maxGroups, matchers, annotations)) {
            List<HistogramGroups.Point> points =
                HistogramGroups.spread(group.points(), minutes, readFrom.getEpochSecond(), to.getEpochSecond());
            read += points.size();
            if (read > budget) {
                throw limits.tooManySamples();
            }
            series.add(new SelectedMetric.Distribution(labels(metric.name(), group.tags()), points.stream()
                .map(p -> new SelectedMetric.Interval(p.time() * 1000 + interval, p.histogram())).toList()));
        }
        budget -= read;
        return series;
    }

    private static int intervals(long rangeMillis, int minutes) {
        return (int) Math.max(rangeMillis / (minutes * 60_000L) + 2, 1);
    }

    private List<HistogramGroups.Group> groups(
        HistogramMetric metric, Instant from, Instant to, int minutes, int maxGroups, List<Matcher> matchers, Annotations annotations
    ) {
        List<Matcher> pushed = new ArrayList<>();
        for (Matcher matcher : matchers) {
            // Pushed down only when one tag can carry the label. With both host.name and host_name a series may show either
            // under host_name, so that matcher is left to the check of the whole label set.
            List<String> named = metric.tagKeys().stream()
                .filter(key -> key.equals(matcher.name()) || MetricNames.escape(key, false).equals(matcher.name())).toList();
            if (named.isEmpty() && !matcher.matches("")) {
                return List.of();
            }
            if (named.size() == 1) {
                pushed.add(new Matcher(matcher.type(), named.getFirst(), matcher.value()));
            }
        }
        Predicate<Labels> matching = matching(matchers);
        HistogramGroups groups = store.histograms(scope.projectId(), new HistogramRead(metric.name(), from, to, minutes,
            metric.tagKeys(), pushed, tags -> matching.test(labels(metric.name(), tags)), maxGroups), interruption);
        if (groups.truncated()) {
            annotations.add(Annotation.unpositioned(
                "PromQL warning: " + metric.name() + " has more than " + maxGroups + " series; only the busiest are read"));
        }
        return groups.groups().stream().filter(g -> matching.test(labels(metric.name(), g.tags()))).toList();
    }

    /**
     * A histogram is charged by its size, as the engine counts it, while the total is built: each point is a copy of the
     * total with every bucket seen so far, so building them all first could take gigabytes.
     */
    private StoredSeries runningTotal(SelectedMetric.Distribution distribution) {
        interruption.check("query execution");
        List<SelectedMetric.Interval> intervals = new ArrayList<>(distribution.intervals());
        intervals.sort(Comparator.comparingLong(SelectedMetric.Interval::end));
        Histogram running = new Histogram();
        List<FloatHistogram> totals = new ArrayList<>(intervals.size());
        long[] times = new long[intervals.size()];
        for (int i = 0; i < intervals.size(); i++) {
            running.merge(intervals.get(i).histogram());
            long end = intervals.get(i).end();
            if (i + 1 < intervals.size() && intervals.get(i + 1).end() == end) {
                continue;
            }
            FloatHistogram total = NativeHistograms.of(running);
            // One sample of each was charged when it was read.
            budget -= Math.max(total.size() / 16, 1) - 1;
            if (budget < 0) {
                throw limits.tooManySamples();
            }
            times[totals.size()] = end;
            totals.add(total);
        }
        int n = totals.size();
        return new StoredSeries(distribution.labels(), Arrays.copyOf(times, n), new double[n],
            totals.toArray(FloatHistogram[]::new), null);
    }

    /**
     * A tag spelled exactly as a label goes first, so a stored host_name is the host_name label even when host.name is
     * stored too. A tag named {@code __name__} cannot replace the metric name.
     */
    private Labels labels(String name, Map<String, String> tags) {
        TreeMap<String, String> sorted = new TreeMap<>(ByteText::compare);
        tags.forEach((key, value) -> {
            if (!value.isEmpty()) {
                sorted.put(key, value);
            }
        });
        LabelsBuilder labels = new LabelsBuilder(Labels.EMPTY).set(Labels.METRIC_NAME, scope.names().metricName(name));
        sorted.forEach((key, value) -> {
            if (labels.get(key).isEmpty() && scope.names().labelNames(key).contains(key)) {
                labels.set(key, value);
            }
        });
        sorted.forEach((key, value) -> {
            for (String label : scope.names().labelNames(key)) {
                if (labels.get(label).isEmpty()) {
                    labels.set(label, value);
                }
            }
        });
        return labels.build();
    }
}
