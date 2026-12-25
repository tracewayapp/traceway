package com.tracewayapp.traceway.dto.metrics;

import java.time.OffsetDateTime;
import java.util.List;

/** The tiles about the requests of an application. */
public record TrafficMetricsResponse(List<Tile> metrics, OffsetDateTime lastUpdated) {}
