package com.tracewayapp.traceway.queries.promql.engine;

import com.tracewayapp.traceway.queries.promql.labels.Labels;

/** The samples of one series inside a range that moves forward with the evaluation time. */
final class Window {
    private final SelectedSeries series;
    private final FloatPoints allFloats;
    private final HistogramPoints allHistograms;
    private int firstFloat;
    private int endFloat;
    private int firstHistogram;
    private int endHistogram;
    private int histogramCost;

    Window(SelectedSeries series, boolean withStarts) {
        this.series = series;
        this.allFloats = withStarts ? series.floats() : series.floats().withoutStarts();
        this.allHistograms = withStarts ? series.histograms() : series.histograms().withoutStarts();
    }

    Labels metric() {
        return series.metric();
    }

    String metricName() {
        return series.metric().metricName();
    }

    /** Moves to the samples after {@code start} up to and including {@code end}; {@code reach} is how far back to read. */
    void moveTo(long start, long end, long reach) {
        while (endFloat < allFloats.size() && allFloats.time(endFloat) <= end) {
            endFloat++;
        }
        while (firstFloat < endFloat && allFloats.time(firstFloat) <= start) {
            firstFloat++;
        }
        if (series.stats() != null) {
            series.stats().read(end - reach, end);
        }
        while (endHistogram < allHistograms.size() && allHistograms.time(endHistogram) <= end) {
            histogramCost += HistogramPoints.sampleCost(allHistograms.value(endHistogram++));
        }
        while (firstHistogram < endHistogram && allHistograms.time(firstHistogram) <= start) {
            histogramCost -= HistogramPoints.sampleCost(allHistograms.value(firstHistogram++));
        }
    }

    FloatPoints floats() {
        return allFloats.slice(firstFloat, endFloat);
    }

    HistogramPoints histograms() {
        return allHistograms.slice(firstHistogram, endHistogram);
    }

    boolean isEmpty() {
        return firstFloat == endFloat && firstHistogram == endHistogram;
    }

    int sampleCost() {
        return endFloat - firstFloat + histogramCost;
    }
}
