package com.tracewayapp.traceway.dto.dashboards;

import java.util.List;

/**
 * The dashboards of a project in tab order.
 *
 * @param canPopulateDefaults the project has none, and there is a template for its framework
 */
public record DashboardListResponse(boolean canPopulateDefaults, List<DashboardSummaryResponse> dashboards, String framework) {}
