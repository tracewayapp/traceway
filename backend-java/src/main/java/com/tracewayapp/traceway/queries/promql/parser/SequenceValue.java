package com.tracewayapp.traceway.queries.promql.parser;

import com.tracewayapp.traceway.queries.promql.histogram.FloatHistogram;
import com.tracewayapp.traceway.queries.text.GoFloat;

/** One value of a series description. {@code histogram} is null for a float; an omitted value has neither. */
public record SequenceValue(double value, boolean omitted, FloatHistogram histogram, boolean hintSet) {
    static final SequenceValue OMITTED = new SequenceValue(0, true, null, false);

    static SequenceValue of(double value) {
        return new SequenceValue(value, false, null, false);
    }

    static SequenceValue of(FloatHistogram histogram, boolean hintSet) {
        return new SequenceValue(0, false, histogram, hintSet);
    }

    @Override
    public String toString() {
        if (omitted) {
            return "_";
        }
        return histogram != null ? histogram.toString() : GoFloat.f(value, 6);
    }
}
