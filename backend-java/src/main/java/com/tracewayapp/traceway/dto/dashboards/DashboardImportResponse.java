package com.tracewayapp.traceway.dto.dashboards;

import java.util.List;

/** The dashboards of an import, and how many of them are new. */
public record DashboardImportResponse(int created, List<DashboardSummaryResponse> dashboards, int updated) {}
