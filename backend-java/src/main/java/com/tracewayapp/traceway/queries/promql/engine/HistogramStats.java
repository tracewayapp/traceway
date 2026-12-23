package com.tracewayapp.traceway.queries.promql.engine;

import com.tracewayapp.traceway.queries.promql.histogram.FloatHistogram;
import com.tracewayapp.traceway.queries.promql.histogram.ResetHint;

/**
 * The histograms of a series without their buckets, for a query that only needs counts and sums. What the buckets say
 * about counter resets is kept in the hints. A reader that skips over samples cannot compare the first one it reads
 * with the one before, so its hint stays unknown.
 */
final class HistogramStats {
    private final long[] allTimes;
    private final long[] times;
    private final FloatHistogram[] stripped;
    private final FloatHistogram[] original;
    private int read = -1;
    private boolean exhausted;
    private long lastTime = Long.MIN_VALUE;

    /** {@code allTimes} includes the samples left out of the histograms: floats and staleness markers. */
    HistogramStats(long[] allTimes, long[] times, FloatHistogram[] histograms) {
        this.allTimes = allTimes;
        this.times = times;
        this.original = histograms;
        this.stripped = new FloatHistogram[histograms.length];
        FloatHistogram previous = null;
        for (int i = 0; i < histograms.length; i++) {
            FloatHistogram h = histograms[i];
            ResetHint hint = h.hint();
            if (hint == ResetHint.UNKNOWN && previous != null) {
                hint = h.detectReset(previous) ? ResetHint.RESET : ResetHint.NOT_RESET;
            }
            previous = h.withHint(hint);
            stripped[i] = strip(h, hint);
        }
    }

    private static FloatHistogram strip(FloatHistogram h, ResetHint hint) {
        return new FloatHistogram(hint, h.schema(), 0, 0, h.count(), h.sum(), null, null, null, null, null);
    }

    /** Reads on until a time, jumping to {@code from} when everything read so far is older. */
    void read(long from, long until) {
        if (!exhausted && from > lastTime) {
            do {
                next();
            } while (!exhausted && lastTime < from);
            markFirst();
        }
        while (!exhausted && lastTime < until) {
            next();
        }
    }

    private void next() {
        read++;
        exhausted = read >= allTimes.length;
        lastTime = exhausted ? lastTime : allTimes[read];
    }

    private void markFirst() {
        int first = indexAt(lastTime);
        if (!exhausted && first < original.length) {
            stripped[first] = strip(original[first], original[first].hint());
        }
    }

    private int indexAt(long time) {
        int i = java.util.Arrays.binarySearch(times, time);
        return i >= 0 ? i : -i - 1;
    }

    FloatHistogram at(long time) {
        return stripped[indexAt(time)];
    }

    /** The histograms, updated in place as reading goes on. */
    FloatHistogram[] histograms() {
        return stripped;
    }
}
