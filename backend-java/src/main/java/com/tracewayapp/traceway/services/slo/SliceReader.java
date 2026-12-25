package com.tracewayapp.traceway.services.slo;

import com.tracewayapp.traceway.models.slo.SliConfig;
import com.tracewayapp.traceway.models.slo.Slo;
import com.tracewayapp.traceway.models.synthetics.CheckResult;
import com.tracewayapp.traceway.models.telemetry.SliBucket;
import com.tracewayapp.traceway.models.telemetry.TimePoint;
import com.tracewayapp.traceway.models.telemetry.histogram.Histogram;
import com.tracewayapp.traceway.models.telemetry.histogram.HistogramPoint;
import com.tracewayapp.traceway.models.telemetry.search.FieldCondition;
import com.tracewayapp.traceway.models.telemetry.search.FieldOperator;
import com.tracewayapp.traceway.models.telemetry.search.SpanField;
import com.tracewayapp.traceway.models.telemetry.search.SpanSearch;
import com.tracewayapp.traceway.models.telemetry.search.Window;
import com.tracewayapp.traceway.repositories.telemetry.CheckResultRepository;
import com.tracewayapp.traceway.repositories.telemetry.HistogramReads;
import com.tracewayapp.traceway.repositories.telemetry.MetricReads;
import com.tracewayapp.traceway.repositories.telemetry.SliReads;
import java.io.IOException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import org.springframework.stereotype.Service;

/** Counts the good and total events of an objective, slice by slice, from raw telemetry. */
@Service
public class SliceReader {
    private final SliReads sliReads;
    private final CheckResultRepository checkResultRepository;
    private final HistogramReads histogramReads;
    private final MetricReads metricReads;
    private final SliQuery sliQuery;

    SliceReader(SliReads sliReads, CheckResultRepository checkResultRepository, HistogramReads histogramReads,
            MetricReads metricReads, SliQuery sliQuery) {
        this.sliReads = sliReads;
        this.checkResultRepository = checkResultRepository;
        this.histogramReads = histogramReads;
        this.metricReads = metricReads;
        this.sliQuery = sliQuery;
    }

    public List<SliBucket> read(Slo slo, Instant from, Instant to) throws IOException {
        Window window = new Window(slo.projectId(), from, to);
        int minutes = slo.sliceMinutes();
        SliReads reads = sliReads;
        return switch (SliConfig.parse(slo.sliKind(), slo.sliConfig())) {
            case SliConfig.Endpoint c -> reads.endpoints(window, c.endpoint(), maxDuration(c.good(), c.latencyThresholdMs()), minutes);
            case SliConfig.Span c -> reads.spans(search(window, c), maxDuration(c.good(), c.latencyThresholdMs()), minutes);
            case SliConfig.Task c -> reads.tasks(window, c.taskName(), minutes);
            case SliConfig.Session c -> reads.sessions(window, c.appVersion(), c.includeMessages(), minutes);
            case SliConfig.Monitor c -> monitors(window, c, minutes);
            case SliConfig.Metric c -> c.aggregation().equals(SliConfig.Metric.DISTRIBUTION)
                    ? observations(window, c, minutes) : values(slo, window, c);
        };
    }

    /** In nanoseconds, null for an availability indicator. */
    private static Long maxDuration(String good, double thresholdMs) {
        return good.equals(SliConfig.LATENCY) ? (Long) (long) (thresholdMs * 1e6) : null;
    }

    private static SpanSearch search(Window window, SliConfig.Span c) {
        List<SpanSearch.Attribute> attributes = c.attributes() == null ? List.of() : c.attributes().stream()
                .map(a -> new SpanSearch.Attribute(a.key(), a.value(), false, false, false)).toList();
        return new SpanSearch(window.projectId(), window.from(), window.to(), c.name(), "", 0, 0, fields(c), attributes);
    }

    private static List<FieldCondition<SpanField>> fields(SliConfig.Span c) {
        List<FieldCondition<SpanField>> fields = new ArrayList<>();
        if (!c.serviceName().isEmpty()) {
            fields.add(new FieldCondition<>(SpanField.SERVICE, FieldOperator.IS, c.serviceName()));
        }
        if (c.kind() != null) {
            fields.add(new FieldCondition<>(SpanField.KIND, FieldOperator.IS, c.kind()));
        }
        return fields;
    }

    private static boolean outside(Window window, Instant slice) {
        return slice.isBefore(window.from()) || !slice.isBefore(window.to());
    }

    /** Runs that never happened say nothing about the monitored service. */
    private List<SliBucket> monitors(Window window, SliConfig.Monitor c, int minutes) {
        TreeMap<Instant, SliBucket> slices = new TreeMap<>();
        for (int checkId : c.checkIds()) {
            for (CheckResult.SeriesPoint p : checkResultRepository
                    .seriesByCheck(window.projectId(), checkId, window.from(), window.to(), minutes)) {
                if (!outside(window, p.bucket())) {
                    slices.merge(p.bucket(), new SliBucket(p.bucket(), p.up(), p.total() - p.missed()),
                            (a, b) -> new SliBucket(a.bucket(), a.good() + b.good(), a.total() + b.total()));
                }
            }
        }
        return List.copyOf(slices.values());
    }

    /** Every observation is an event, so a slice without any neither helps nor hurts. */
    private List<SliBucket> observations(Window window, SliConfig.Metric c, int minutes) {
        List<SliBucket> slices = new ArrayList<>();
        for (List<HistogramPoint> points : histogramReads
                .query(window, c.metricName(), minutes, tags(c), List.of(), 1).groups().values()) {
            for (HistogramPoint p : points) {
                if (!outside(window, p.timestamp())) {
                    slices.add(new SliBucket(p.timestamp(), Math.round(good(p.histogram(), c)), Math.round(p.histogram().count())));
                }
            }
        }
        return slices;
    }

    private static double good(Histogram histogram, SliConfig.Metric c) {
        boolean above = c.operator().startsWith("gt");
        // An observation exactly on the threshold is on the upper side for "lt" and "gte".
        boolean exclusive = c.operator().equals("lt") || c.operator().equals("gte");
        double below = histogram.countAtOrBelow(exclusive ? Math.nextDown(c.limit()) : c.limit());
        return above ? histogram.count() - below : below;
    }

    private static Map<String, String> tags(SliConfig.Metric c) {
        return c.tags() == null ? Map.of() : c.tags();
    }

    /** One event per slice: whether the value of the slice is on the good side of the threshold. */
    private List<SliBucket> values(Slo slo, Window window, SliConfig.Metric c) {
        Map<Long, Double> values = c.type().isEmpty() ? points(window, c, slo.sliceMinutes())
                : sliQuery.slices(slo, c, window.from(), window.to());
        List<SliBucket> slices = new ArrayList<>();
        for (Instant at = window.from(); at.isBefore(window.to()); at = at.plus(slo.slice())) {
            Double value = values.get(at.getEpochSecond());
            boolean counts = value != null || c.missingIsBad() && !at.isBefore(slo.missingCountsFrom());
            slices.add(new SliBucket(at, value != null && c.isGood(value) ? 1 : 0, counts ? 1 : 0));
        }
        return slices;
    }

    private Map<Long, Double> points(Window window, SliConfig.Metric c, int minutes) {
        Map<Long, Double> values = new HashMap<>();
        for (List<TimePoint> points : metricReads.query(new MetricReads.Query(window, c.metricName(), minutes,
                c.aggregation(), tags(c), List.of(), 1)).byKey().values()) {
            points.forEach(p -> values.put(p.timestamp().getEpochSecond(), p.value()));
        }
        return values;
    }
}
