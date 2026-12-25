package com.tracewayapp.traceway.dto.telemetry;

import com.tracewayapp.traceway.models.telemetry.EndpointStats;
import java.util.List;

/**
 * What needs attention in a project, from the last 24 hours.
 *
 * @param hasData false while the setup guide is shown instead
 */
public record HomeOverviewResponse(List<IssueResponse> recentIssues, List<EndpointStats> worstEndpoints,
        boolean hasData) {}
