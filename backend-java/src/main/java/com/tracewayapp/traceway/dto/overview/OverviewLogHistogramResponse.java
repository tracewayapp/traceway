package com.tracewayapp.traceway.dto.overview;

import com.tracewayapp.traceway.models.telemetry.LogLevelCounts;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/** How many logs there are of each level over time, and in every project of the organization that has any. */
public record OverviewLogHistogramResponse(long intervalSeconds, long total, List<LogLevelCounts> buckets,
        Map<UUID, Long> projectCounts) {}
