package com.tracewayapp.traceway.queries.promql.engine;

import com.tracewayapp.traceway.queries.promql.histogram.FloatHistogram;
import java.util.Arrays;

/** Histogram samples in time order. A slice shares the arrays of the points it was cut from. */
public final class HistogramPoints {
    public static final HistogramPoints NONE = new HistogramPoints(new long[0], new FloatHistogram[0], null);

    private long[] times;
    private FloatHistogram[] values;
    private final long[] starts;
    private final int from;
    private int to;

    public HistogramPoints(int capacity) {
        this(new long[capacity], new FloatHistogram[capacity], null, 0, 0);
    }

    public HistogramPoints(long[] times, FloatHistogram[] values, long[] starts) {
        this(times, values, starts, 0, times.length);
    }

    private HistogramPoints(long[] times, FloatHistogram[] values, long[] starts, int from, int to) {
        this.times = times;
        this.values = values;
        this.starts = starts;
        this.from = from;
        this.to = to;
    }

    public int size() {
        return to - from;
    }

    public boolean isEmpty() {
        return to == from;
    }

    public long time(int i) {
        return times[from + i];
    }

    public FloatHistogram value(int i) {
        return values[from + i];
    }

    /** 0 when unknown. */
    public long start(int i) {
        return starts == null ? 0 : starts[from + i];
    }

    public void add(long time, FloatHistogram value) {
        if (to == times.length) {
            int capacity = Math.max(4, to * 2);
            times = Arrays.copyOf(times, capacity);
            values = Arrays.copyOf(values, capacity);
        }
        times[to] = time;
        values[to++] = value;
    }

    void set(int i, FloatHistogram value) {
        values[from + i] = value;
    }

    public HistogramPoints slice(int first, int end) {
        return new HistogramPoints(times, values, starts, from + first, from + end);
    }

    HistogramPoints withoutStarts() {
        return starts == null ? this : new HistogramPoints(times, values, null, from, to);
    }

    /** What the points count for in the sample limit. */
    int sampleCost() {
        int cost = 0;
        for (int i = from; i < to; i++) {
            cost += sampleCost(values[i]);
        }
        return cost;
    }

    static int sampleCost(FloatHistogram h) {
        return (h.size() + 8) / 16;
    }

    /** The first point after the time, or {@link #size()}. */
    int firstAfter(long time) {
        int low = 0;
        int high = size();
        while (low < high) {
            int mid = (low + high) >>> 1;
            if (time(mid) > time) {
                high = mid;
            } else {
                low = mid + 1;
            }
        }
        return low;
    }
}
