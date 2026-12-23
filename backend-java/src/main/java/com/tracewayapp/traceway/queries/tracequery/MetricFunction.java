package com.tracewayapp.traceway.queries.tracequery;

import com.tracewayapp.traceway.queries.tracequery.MetricGrid.Cell;
import java.util.Arrays;

enum MetricFunction {
    RATE("rate"), COUNT("count_over_time"), MIN("min_over_time"), MAX("max_over_time"), AVERAGE("avg_over_time"), SUM("sum_over_time"),
    QUANTILE("quantile_over_time"), HISTOGRAM("histogram_over_time"), COMPARE("compare");

    private final String text;

    MetricFunction(String text) {
        this.text = text;
    }

    /** Null for a word that is no metrics function. */
    static MetricFunction of(String text) {
        return Arrays.stream(values()).filter(function -> function.text.equals(text)).findFirst().orElse(null);
    }

    /** Whether it counts spans, so that an interval without spans has a zero. */
    boolean isCount() {
        return this == RATE || this == COUNT || this == HISTOGRAM || this == COMPARE;
    }

    /** The sample of an interval of {@code seconds}, for every function but {@link #QUANTILE}. NaN for none. */
    double sample(Cell cell, double seconds) {
        return switch (this) {
            case RATE -> seconds > 0 ? cell.spans() / seconds : Double.NaN;
            case COUNT, HISTOGRAM, COMPARE -> cell.spans();
            case MIN -> cell.min();
            case MAX -> cell.max();
            case SUM -> cell.sum();
            case AVERAGE -> cell.mean();
            case QUANTILE -> throw new IllegalStateException("a quantile needs its rank");
        };
    }
}
