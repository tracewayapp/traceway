package com.tracewayapp.traceway.dto.dashboards;

import com.tracewayapp.traceway.models.dashboards.Dashboard;
import org.jspecify.annotations.Nullable;

/** A dashboard without its widgets, as lists show it and changes answer it. */
public record DashboardSummaryResponse(
    int id, String name, String description, int organizationId, @Nullable String templateKey) {
    public static DashboardSummaryResponse of(Dashboard dashboard) {
        return new DashboardSummaryResponse(dashboard.id(), dashboard.name(), dashboard.description(),
                dashboard.organizationId(), dashboard.templateKey());
    }
}
