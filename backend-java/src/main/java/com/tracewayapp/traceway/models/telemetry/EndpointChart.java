package com.tracewayapp.traceway.models.telemetry;

import java.time.Instant;
import java.util.List;

/** The five largest endpoints over time, and "Other" for the rest. */
public record EndpointChart(List<String> endpoints, List<Point> series) {
    public record Point(Instant timestamp, String endpoint, double value) {}
}
