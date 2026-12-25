package com.tracewayapp.traceway.dto.metrics;

import com.tracewayapp.traceway.models.telemetry.TimePoint;
import java.util.List;

/** What one server contributes to a tile. */
public record TileServer(String serverName, double value, List<TimePoint> trend) {}
