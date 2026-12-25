package com.tracewayapp.traceway.services.clientmetrics;

import java.util.Map;

/** The {@code clientMetrics} block of /api/health/deep. Counters are since process start. */
public record HealthStats(
        long requests,
        long observations,
        long cells,
        long maxCells,
        long foldedDimensions,
        long flushes,
        long lastFlushMs,
        long lastFlushRows,
        long duplicatePayloads,
        Map<String, Long> dropped,
        long droppedTotal) {}
