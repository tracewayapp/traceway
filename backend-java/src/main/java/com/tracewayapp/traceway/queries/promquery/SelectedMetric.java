package com.tracewayapp.traceway.queries.promquery;

import com.tracewayapp.traceway.queries.promql.labels.Labels;
import com.tracewayapp.traceway.telemetry.histogram.Histogram;
import java.util.List;

/** A series on its way from storage to the engine. */
sealed interface SelectedMetric {
    Labels labels();

    /** @param counter whether the samples only grow, so they are added up when series are joined */
    record Points(Labels labels, long[] times, double[] values, boolean counter) implements SelectedMetric {}

    /** One stored histogram per interval, not added up yet. */
    record Distribution(Labels labels, List<Interval> intervals) implements SelectedMetric {}

    /** @param end in Unix milliseconds */
    record Interval(long end, Histogram histogram) {}
}
