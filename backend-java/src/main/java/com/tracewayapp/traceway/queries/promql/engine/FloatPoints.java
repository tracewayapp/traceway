package com.tracewayapp.traceway.queries.promql.engine;

import java.util.Arrays;

/** Float samples in time order. A slice shares the arrays of the points it was cut from. */
public final class FloatPoints {
    public static final FloatPoints NONE = new FloatPoints(new long[0], new double[0], null);

    private long[] times;
    private double[] values;
    private final long[] starts;
    private final int from;
    private int to;

    public FloatPoints(int capacity) {
        this(new long[capacity], new double[capacity], null, 0, 0);
    }

    /** {@code starts} holds when the counter behind each sample started, null when that is not known. */
    public FloatPoints(long[] times, double[] values, long[] starts) {
        this(times, values, starts, 0, times.length);
    }

    private FloatPoints(long[] times, double[] values, long[] starts, int from, int to) {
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

    public double value(int i) {
        return values[from + i];
    }

    /** 0 when unknown. */
    public long start(int i) {
        return starts == null ? 0 : starts[from + i];
    }

    public void add(long time, double value) {
        if (to == times.length) {
            int capacity = Math.max(8, to * 2);
            times = Arrays.copyOf(times, capacity);
            values = Arrays.copyOf(values, capacity);
        }
        times[to] = time;
        values[to++] = value;
    }

    void set(int i, double value) {
        values[from + i] = value;
    }

    public FloatPoints slice(int first, int end) {
        return new FloatPoints(times, values, starts, from + first, from + end);
    }

    FloatPoints withoutStarts() {
        return starts == null ? this : new FloatPoints(times, values, null, from, to);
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
