package com.tracewayapp.traceway.services.clientmetrics;

import com.tracewayapp.traceway.models.telemetry.histogram.Histogram;
import io.opentelemetry.proto.metrics.v1.ExponentialHistogramDataPoint;
import io.opentelemetry.proto.metrics.v1.HistogramDataPoint;

/** Converts OTLP histogram points to the stored histogram. */
public final class Histograms {
    private Histograms() {}

    public static Histogram of(ExponentialHistogramDataPoint point, double weight) {
        return Histogram.of(new Histogram.ExponentialPoint(point.getScale(), point.hasSum() ? (Double) point.getSum() : null,
                point.hasMin() ? (Double) point.getMin() : null, point.hasMax() ? (Double) point.getMax() : null,
                point.getZeroCount(), point.getPositive().getOffset(), point.getPositive().getBucketCountsList()), weight);
    }

    public static Histogram of(HistogramDataPoint point, double weight) {
        return Histogram.of(new Histogram.ExplicitPoint(point.getExplicitBoundsList(), point.getBucketCountsList(),
                point.hasSum() ? (Double) point.getSum() : null, point.hasMin() ? (Double) point.getMin() : null,
                point.hasMax() ? (Double) point.getMax() : null), weight);
    }
}
