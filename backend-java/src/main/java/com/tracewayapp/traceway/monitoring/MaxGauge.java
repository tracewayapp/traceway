package com.tracewayapp.traceway.monitoring;

import io.opentelemetry.api.common.Attributes;
import io.opentelemetry.api.metrics.ObservableDoubleMeasurement;

import java.util.HashMap;
import java.util.Map;

/** The largest value per tag set since the last export, so a spike between two exports is never lost. */
final class MaxGauge {
    private Map<Attributes, Double> values = new HashMap<>();

    synchronized void record(double value, Attributes tags) {
        values.merge(tags, value, Math::max);
    }

    void observe(ObservableDoubleMeasurement measurement) {
        drain().forEach((tags, value) -> measurement.record(value, tags));
    }

    private synchronized Map<Attributes, Double> drain() {
        Map<Attributes, Double> window = values;
        values = new HashMap<>();
        return window;
    }
}
