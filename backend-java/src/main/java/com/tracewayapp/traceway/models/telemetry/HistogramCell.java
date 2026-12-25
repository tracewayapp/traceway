package com.tracewayapp.traceway.models.telemetry;

import com.tracewayapp.traceway.models.telemetry.histogram.Histogram;
import java.time.Instant;
import java.util.Map;
import java.util.UUID;

/**
 * The stored unit of a distribution metric: every observation of one metric with one set of dimensions in one minute,
 * merged. The number of cells follows the dimension combinations, never the number of clients.
 */
public record HistogramCell(UUID projectId, String name, Instant recordedAt, Map<String, String> dims, Histogram histogram) {}
