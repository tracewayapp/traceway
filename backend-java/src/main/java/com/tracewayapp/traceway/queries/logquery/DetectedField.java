package com.tracewayapp.traceway.queries.logquery;

/** @param type what all values look like: int, float, boolean, duration or string */
public record DetectedField(String label, String type, int cardinality) {}
