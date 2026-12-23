package com.tracewayapp.traceway.queries.promql.engine;

import com.tracewayapp.traceway.queries.text.GoMath;
import java.util.List;

/** The scalar parameter of an aggregation at every step, such as the k of {@code topk}. */
final class AggregationParameter {
    private final FloatPoints values;
    private final double min;
    private final double max;
    private boolean nan;

    /** {@code series} is the evaluated parameter, empty for an aggregation without one. */
    AggregationParameter(List<Series> series) {
        values = series.isEmpty() ? FloatPoints.NONE : series.getFirst().floats();
        double low = values.isEmpty() ? 0 : Double.MAX_VALUE;
        double high = values.isEmpty() ? 0 : -Double.MAX_VALUE;
        for (int i = 0; i < values.size(); i++) {
            low = GoMath.min(low, values.value(i));
            high = GoMath.max(high, values.value(i));
            nan |= Double.isNaN(values.value(i));
        }
        min = low;
        max = high;
    }

    double at(int step) {
        return step < values.size() ? values.value(step) : 0;
    }

    double min() {
        return min;
    }

    double max() {
        return max;
    }

    boolean hasNaN() {
        return nan;
    }
}
