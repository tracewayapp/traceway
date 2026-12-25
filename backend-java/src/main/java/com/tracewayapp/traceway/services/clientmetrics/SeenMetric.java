package com.tracewayapp.traceway.services.clientmetrics;

/** A metric a flush wrote for a project, for the metric registry. */
record SeenMetric(String name, String unit, boolean histogram) {}
