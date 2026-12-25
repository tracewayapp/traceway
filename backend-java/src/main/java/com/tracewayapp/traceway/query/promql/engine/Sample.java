package com.tracewayapp.traceway.query.promql.engine;

import com.tracewayapp.traceway.query.promql.histogram.FloatHistogram;
import com.tracewayapp.traceway.query.promql.labels.Labels;
import com.tracewayapp.traceway.util.FloatText;

/** One element of an instant vector. {@code histogram} is null for a float sample. */
public record Sample(Labels metric, long time, double value, FloatHistogram histogram, boolean dropName) {
    static Sample of(double value) {
        return new Sample(Labels.EMPTY, 0, value, null, false);
    }

    static Sample of(Labels metric, double value, boolean dropName) {
        return new Sample(metric, 0, value, null, dropName);
    }

    static Sample of(FloatHistogram histogram) {
        return new Sample(Labels.EMPTY, 0, 0, histogram, false);
    }

    int sampleCost() {
        return histogram == null ? 1 : 1 + histogram.size() / 16;
    }

    @Override
    public String toString() {
        return metric + " => " + (histogram == null ? FloatText.f(value) : histogram.toString()) + " @[" + time + "]";
    }
}
