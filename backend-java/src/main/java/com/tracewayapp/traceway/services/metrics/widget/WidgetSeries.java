package com.tracewayapp.traceway.services.metrics.widget;

import com.tracewayapp.traceway.models.telemetry.TimePoint;
import com.tracewayapp.traceway.query.promql.engine.FloatPoints;
import com.tracewayapp.traceway.query.promql.engine.QueryValue;
import com.tracewayapp.traceway.query.promql.engine.Sample;
import com.tracewayapp.traceway.query.promql.engine.Series;
import com.tracewayapp.traceway.query.promql.labels.Label;
import com.tracewayapp.traceway.query.promql.labels.Labels;
import com.tracewayapp.traceway.query.promql.labels.LabelsBuilder;
import com.tracewayapp.traceway.query.text.ByteText;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.function.UnaryOperator;

/** Turns the result of a query into what a widget draws. */
final class WidgetSeries {
    static final String RANGE_VECTOR = "the query returns a range vector; a widget needs a number per series, for example"
        + " rate(metric[5m]) instead of metric[5m]";
    private static final String HISTOGRAMS = "the query returns native histograms; reduce them to numbers, for example with"
        + " histogram_quantile(0.95, sum(rate(metric[$__rate_interval])))";
    /** The most series of one source. */
    private static final int MAX_SERIES = 200;
    /** Names the only series of a result without labels. */
    private static final String ALL = "__all__";

    private record Line(Labels labels, List<TimePoint> points) {}

    private final Map<String, Line> lines = new TreeMap<>(ByteText::compare);
    private final UnaryOperator<Instant> timestamp;
    private String problem = "";

    private WidgetSeries(UnaryOperator<Instant> timestamp) {
        this.timestamp = timestamp;
    }

    /** @param timestamp what a point's time is shown as */
    static WidgetResult of(QueryValue value, boolean wholeRange, boolean hideQueryText, UnaryOperator<Instant> timestamp) {
        WidgetSeries series = new WidgetSeries(timestamp);
        series.read(value, wholeRange);
        return series.problem.isEmpty() ? series.result(hideQueryText) : WidgetResult.problem(422, series.problem);
    }

    private void read(QueryValue value, boolean wholeRange) {
        switch (value) {
            case QueryValue.Matrix _ when wholeRange -> problem = RANGE_VECTOR;
            case QueryValue.Matrix matrix -> {
                for (Series series : matrix.series()) {
                    requireNumbers(series.histograms().isEmpty());
                    FloatPoints floats = series.floats();
                    List<TimePoint> points = new ArrayList<>(floats.size());
                    for (int i = 0; i < floats.size(); i++) {
                        addPoint(points, floats.time(i), floats.value(i));
                    }
                    addLine(series.metric(), points);
                }
            }
            case QueryValue.Vector vector -> {
                for (Sample sample : vector.samples()) {
                    requireNumbers(sample.histogram() == null);
                    addLine(sample.metric(), sample.time(), sample.value());
                }
            }
            case QueryValue.Scalar scalar -> addLine(Labels.EMPTY, scalar.time(), scalar.value());
            case QueryValue.Text _ -> problem = "the query returns a " + value.type() + "; a widget needs a number per series";
        }
    }

    private void requireNumbers(boolean areNumbers) {
        if (!areNumbers) {
            problem = HISTOGRAMS;
        }
    }

    /** JSON has no number for NaN and infinity, so such a point is left out, and with it a series that has no other. */
    private void addPoint(List<TimePoint> points, long millis, double value) {
        if (Double.isFinite(value)) {
            points.add(new TimePoint(timestamp.apply(Instant.ofEpochMilli(millis)), value));
        }
    }

    private void addLine(Labels labels, long millis, double value) {
        List<TimePoint> points = new ArrayList<>(1);
        addPoint(points, millis, value);
        addLine(labels, points);
    }

    private void addLine(Labels labels, List<TimePoint> points) {
        if (!points.isEmpty()) {
            lines.put(key(labels), new Line(labels, points));
        }
    }

    private static String key(Labels labels) {
        return labels.isEmpty() ? ALL : labels.toString();
    }

    private WidgetResult result(boolean hideQueryText) {
        List<Line> shown = lines.values().stream().limit(MAX_SERIES).toList();
        Set<String> varying = hideQueryText ? varyingLabels(shown) : null;
        Map<String, List<TimePoint>> series = new TreeMap<>(ByteText::compare);
        shown.forEach(line -> series.put(key(varying == null ? line.labels : only(varying, line.labels)), line.points));
        return new WidgetResult(series, lines.size() > MAX_SERIES, 0, "");
    }

    /**
     * The labels whose values differ between the series, or that some series lack. One that every series shares may be pinned by
     * a matcher of the query, such as an account, which a viewer who must not see the query must not learn.
     */
    private static Set<String> varyingLabels(List<Line> lines) {
        Map<String, Set<String>> values = new HashMap<>();
        Map<String, Integer> present = new HashMap<>();
        for (Line line : lines) {
            for (Label label : line.labels) {
                values.computeIfAbsent(label.name(), _ -> new HashSet<>()).add(label.value());
                present.merge(label.name(), 1, Integer::sum);
            }
        }
        Set<String> varying = new HashSet<>();
        values.forEach((name, distinct) -> {
            if (distinct.size() > 1 || present.get(name) < lines.size()) {
                varying.add(name);
            }
        });
        return varying;
    }

    private static Labels only(Set<String> names, Labels labels) {
        LabelsBuilder kept = new LabelsBuilder(labels);
        labels.forEach(label -> {
            if (!names.contains(label.name())) {
                kept.delete(label.name());
            }
        });
        return kept.build();
    }
}
