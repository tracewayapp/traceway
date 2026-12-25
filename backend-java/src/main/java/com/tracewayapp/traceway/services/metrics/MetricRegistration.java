package com.tracewayapp.traceway.services.metrics;

/** A metric seen in an upload. An empty unit or type is replaced by the defaults of the name. */
public record MetricRegistration(String name, String unit, String type) {
    public static final String GAUGE = "gauge";
    public static final String COUNTER = "counter";
    public static final String HISTOGRAM = "histogram";
}
