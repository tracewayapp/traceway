package com.tracewayapp.traceway.queries.promql.engine;

import com.tracewayapp.traceway.queries.promql.histogram.FloatHistogram;

/** One sample of a range: a float, or a histogram when that is not null. {@code start} is 0 when unknown. */
record Point(long time, long start, double value, FloatHistogram histogram) {
    static Point of(FloatPoints floats, int i) {
        return new Point(floats.time(i), floats.start(i), floats.value(i), null);
    }

    static Point of(HistogramPoints histograms, int i) {
        return new Point(histograms.time(i), histograms.start(i), 0, histograms.value(i));
    }

    /** Whether the start times say that the counter was reset between an earlier sample and this one. */
    boolean isResetSince(Point earlier) {
        return StartTimes.isReset(earlier.start, earlier.time, start, time);
    }
}
