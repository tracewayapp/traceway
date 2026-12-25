package com.tracewayapp.traceway.dto.telemetry;

import com.tracewayapp.traceway.models.telemetry.LogLevelCounts;
import java.util.List;

/** How many logs there are of each level over time. */
public record LogHistogramResponse(long intervalSeconds, long total, List<LogLevelCounts> buckets) {}
