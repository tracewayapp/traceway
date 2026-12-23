package com.tracewayapp.traceway.queries.promql.engine;

import com.tracewayapp.traceway.queries.promql.SpecialValues;
import com.tracewayapp.traceway.queries.promql.histogram.FloatHistogram;
import com.tracewayapp.traceway.queries.promql.labels.Labels;

/**
 * A series as storage holds it, in time order with one sample per timestamp.
 *
 * @param histograms null when every sample is a float, else null at the positions of floats
 * @param starts when the counter behind each sample started, null when unknown
 */
public record StoredSeries(Labels metric, long[] times, double[] values, FloatHistogram[] histograms, long[] starts) {
    public StoredSeries(Labels metric, long[] times, double[] values) {
        this(metric, times, values, null, null);
    }

    int size() {
        return times.length;
    }

    boolean isStale(int i) {
        FloatHistogram h = histogram(i);
        return SpecialValues.isStale(h == null ? values[i] : h.sum());
    }

    FloatHistogram histogram(int i) {
        return histograms == null ? null : histograms[i];
    }
}
