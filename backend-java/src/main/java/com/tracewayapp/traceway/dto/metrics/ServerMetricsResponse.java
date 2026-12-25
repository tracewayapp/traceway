package com.tracewayapp.traceway.dto.metrics;

import java.time.OffsetDateTime;
import java.util.List;

/** The tiles of an application or of its servers, and every server there is to choose from. */
public record ServerMetricsResponse(List<Tile> metrics, List<String> availableServers, OffsetDateTime lastUpdated) {}
