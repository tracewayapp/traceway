package com.tracewayapp.traceway.dto.dashboards;

import java.util.List;

/** The converted dashboard, and what could not be converted. */
public record GrafanaImportResponse(DashboardSummaryResponse dashboard, List<String> warnings) {}
