package com.tracewayapp.traceway.queries.promql.engine;

import com.tracewayapp.traceway.queries.promql.histogram.FloatHistogram;

/** Finds the sample an instant selector sees at a time: the latest one within the lookback, unless it marks an end. */
final class SeriesReader {
    private final StoredSeries series;
    private final long lookback;
    private final HistogramStats stats;
    /** The first sample after the last looked up time. */
    private int next;

    /** {@code statsOnly} leaves the buckets out of histograms. */
    SeriesReader(StoredSeries series, long lookback, boolean statsOnly) {
        this.series = series;
        this.lookback = lookback;
        this.stats = statsOnly ? SelectedSeries.statsOf(series) : null;
    }

    /** The index of the sample at a time in milliseconds, or -1. Times have to come in order. */
    int find(long time) {
        long[] times = series.times();
        while (next < times.length && times[next] <= time) {
            next++;
        }
        if (stats != null) {
            stats.read(time - lookback, time);
        }
        int i = next - 1;
        // Of several samples at this very time Prometheus stops at the first.
        while (i > 0 && times[i] == time && times[i - 1] == time) {
            i--;
        }
        return i < 0 || times[i] != time && times[i] <= time - lookback || series.isStale(i) ? -1 : i;
    }

    FloatHistogram histogram(int i) {
        return stats == null || series.histogram(i) == null ? series.histogram(i) : stats.at(series.times()[i]);
    }
}
