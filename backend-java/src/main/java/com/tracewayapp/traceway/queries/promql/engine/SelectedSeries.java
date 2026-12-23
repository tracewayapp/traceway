package com.tracewayapp.traceway.queries.promql.engine;

import com.tracewayapp.traceway.queries.promql.histogram.FloatHistogram;
import com.tracewayapp.traceway.queries.promql.histogram.ResetHint;
import com.tracewayapp.traceway.queries.promql.labels.Labels;
import java.util.Arrays;

/**
 * The samples a range selector reads from one series, without staleness markers.
 *
 * @param stats set when only counts and sums are needed; {@code histograms} are then its stripped ones
 */
record SelectedSeries(Labels metric, boolean dropName, FloatPoints floats, HistogramPoints histograms, HistogramStats stats) {
    static SelectedSeries of(StoredSeries series, boolean statsOnly) {
        int n = series.size();
        int floats = 0;
        int histograms = 0;
        for (int i = 0; i < n; i++) {
            if (!series.isStale(i)) {
                if (series.histogram(i) == null) {
                    floats++;
                } else {
                    histograms++;
                }
            }
        }
        if (floats == n) {
            return new SelectedSeries(series.metric(), false,
                new FloatPoints(series.times(), series.values(), series.starts()), HistogramPoints.NONE, null);
        }
        long[] floatTimes = new long[floats];
        double[] values = new double[floats];
        long[] floatStarts = series.starts() == null ? null : new long[floats];
        long[] histogramTimes = new long[histograms];
        FloatHistogram[] histogramValues = new FloatHistogram[histograms];
        long[] histogramStarts = series.starts() == null ? null : new long[histograms];
        int f = 0;
        int h = 0;
        for (int i = 0; i < n; i++) {
            if (series.isStale(i)) {
                continue;
            }
            FloatHistogram histogram = series.histogram(i);
            if (histogram == null) {
                floatTimes[f] = series.times()[i];
                values[f] = series.values()[i];
                if (floatStarts != null) {
                    floatStarts[f] = series.starts()[i];
                }
                f++;
            } else {
                histogramTimes[h] = series.times()[i];
                histogramValues[h] = histogram;
                if (histogramStarts != null) {
                    histogramStarts[h] = series.starts()[i];
                }
                h++;
            }
        }
        HistogramStats stats = statsOnly && h > 0
            ? new HistogramStats(series.times(), histogramTimes, histogramValues) : null;
        return new SelectedSeries(series.metric(), false, new FloatPoints(floatTimes, values, floatStarts),
            new HistogramPoints(histogramTimes, stats == null ? histogramValues : stats.histograms(), histogramStarts), stats);
    }

    /** The result of a subquery. Its samples are not consecutive, so what they say about counter resets is void. */
    static SelectedSeries of(Series series) {
        HistogramPoints points = series.histograms();
        for (int i = 0; i < points.size(); i++) {
            FloatHistogram h = points.value(i);
            if (h.hint() == ResetHint.RESET || h.hint() == ResetHint.NOT_RESET) {
                points.set(i, h.withHint(ResetHint.UNKNOWN));
            }
        }
        return new SelectedSeries(series.metric(), series.dropName(), series.floats(), points, null);
    }

    static HistogramStats statsOf(StoredSeries series) {
        if (series.histograms() == null || Arrays.stream(series.histograms()).allMatch(h -> h == null)) {
            return null;
        }
        return of(series, true).stats();
    }
}
