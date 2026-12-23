package com.tracewayapp.traceway.queries.promql.engine;

import com.tracewayapp.traceway.queries.promql.histogram.FloatHistogram;
import com.tracewayapp.traceway.queries.promql.labels.Labels;
import com.tracewayapp.traceway.queries.text.GoFloat;
import java.util.List;

/** One series of a result: its labels and its samples over the evaluated range. */
public final class Series {
    private Labels metric;
    /** Set when the metric name goes away at the end of the query. */
    private boolean dropName;
    private FloatPoints floats;
    private HistogramPoints histograms;

    public Series(Labels metric, boolean dropName, FloatPoints floats, HistogramPoints histograms) {
        this.metric = metric;
        this.dropName = dropName;
        this.floats = floats;
        this.histograms = histograms;
    }

    Series(Labels metric, boolean dropName) {
        this(metric, dropName, null, null);
    }

    static Series of(Sample sample) {
        Series series = new Series(sample.metric(), sample.dropName());
        series.add(sample.time(), sample.value(), sample.histogram(), 1);
        return series;
    }

    public Labels metric() {
        return metric;
    }

    boolean dropName() {
        return dropName;
    }

    void rename(Labels newMetric, boolean newDropName) {
        metric = newMetric;
        dropName = newDropName;
    }

    public FloatPoints floats() {
        return floats == null ? FloatPoints.NONE : floats;
    }

    public HistogramPoints histograms() {
        return histograms == null ? HistogramPoints.NONE : histograms;
    }

    boolean isEmpty() {
        return floats().isEmpty() && histograms().isEmpty();
    }

    /** Appends a sample; {@code steps} is how many the series may get. */
    void add(long time, double value, FloatHistogram histogram, int steps) {
        if (histogram == null) {
            if (floats == null) {
                floats = new FloatPoints(Math.min(steps, 5000));
            }
            floats.add(time, value);
        } else {
            if (histograms == null) {
                histograms = new HistogramPoints(Math.min(steps, 5000));
            }
            histograms.add(time, histogram);
        }
    }

    /** Whether the last sample is at this time. */
    boolean endsAt(long time) {
        return !floats().isEmpty() && floats.time(floats.size() - 1) == time
            || !histograms().isEmpty() && histograms.time(histograms.size() - 1) == time;
    }

    static long sampleCost(List<Series> matrix) {
        long cost = 0;
        for (Series series : matrix) {
            cost += series.sampleCost();
        }
        return cost;
    }

    int sampleCost() {
        return floats().size() + histograms().sampleCost();
    }

    @Override
    public String toString() {
        StringBuilder out = new StringBuilder(metric.toString()).append(" =>\n");
        String separator = "";
        for (int i = 0; i < floats().size(); i++) {
            out.append(separator).append(GoFloat.f(floats.value(i))).append(" @[").append(floats.time(i)).append(']');
            separator = "\n";
        }
        for (int i = 0; i < histograms().size(); i++) {
            out.append(separator).append(histograms.value(i)).append(" @[").append(histograms.time(i)).append(']');
            separator = "\n";
        }
        return out.toString();
    }
}
