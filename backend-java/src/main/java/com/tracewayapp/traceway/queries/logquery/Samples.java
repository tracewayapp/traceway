package com.tracewayapp.traceway.queries.logquery;

import java.util.Arrays;

/** The values of one series before windows are drawn over them. Times are in nanoseconds. */
final class Samples {
    private long[] times = new long[8];
    private double[] values = new double[8];
    private int size;
    private boolean sorted = true;

    void add(long time, double value) {
        if (size == times.length) {
            times = Arrays.copyOf(times, size * 2);
            values = Arrays.copyOf(values, size * 2);
        }
        sorted &= size == 0 || times[size - 1] <= time;
        times[size] = time;
        values[size++] = value;
    }

    int size() {
        return size;
    }

    long time(int i) {
        return times[i];
    }

    double value(int i) {
        return values[i];
    }

    double[] values() {
        return Arrays.copyOf(values, size);
    }

    /** Orders the samples by time and keeps those of the same time in the order they came. */
    void sort() {
        if (sorted) {
            return;
        }
        long[] fromTimes = times;
        double[] fromValues = values;
        long[] toTimes = new long[size];
        double[] toValues = new double[size];
        for (int width = 1; width < size && width > 0; width *= 2) {
            for (int start = 0; start < size; start += 2 * width) {
                int middle = Math.min(start + width, size);
                int end = Math.min(middle + width, size);
                int left = start;
                int right = middle;
                for (int i = start; i < end; i++) {
                    boolean takesLeft = left < middle && (right == end || fromTimes[left] <= fromTimes[right]);
                    int from = takesLeft ? left++ : right++;
                    toTimes[i] = fromTimes[from];
                    toValues[i] = fromValues[from];
                }
            }
            long[] spareTimes = fromTimes;
            double[] spareValues = fromValues;
            fromTimes = toTimes;
            fromValues = toValues;
            toTimes = spareTimes;
            toValues = spareValues;
        }
        times = fromTimes;
        values = fromValues;
        sorted = true;
    }
}
