package com.tracewayapp.traceway.dto.telemetry;

import com.tracewayapp.traceway.models.telemetry.EndpointStats;
import java.util.List;
import org.jspecify.annotations.Nullable;

/**
 * What needs attention in a project, from the last 24 hours.
 *
 * @param hasData false while the setup guide is shown instead
 */
public record HomeOverviewResponse(@Nullable List<IssueResponse> recentIssues, @Nullable List<EndpointStats> worstEndpoints,
        boolean hasData) {}
