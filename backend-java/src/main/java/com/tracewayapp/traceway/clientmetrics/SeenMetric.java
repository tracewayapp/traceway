package com.tracewayapp.traceway.clientmetrics;

/** A metric a flush wrote for a project, for the metric registry. */
public record SeenMetric(String name, String unit, boolean histogram) {}
