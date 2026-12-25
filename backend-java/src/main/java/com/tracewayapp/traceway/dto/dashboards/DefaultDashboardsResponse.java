package com.tracewayapp.traceway.dto.dashboards;

import com.tracewayapp.traceway.models.dashboards.Dashboard;
import java.util.List;

/** The default dashboards a project just got. */
public record DefaultDashboardsResponse(List<DashboardSummaryResponse> dashboards) {
    public static DefaultDashboardsResponse of(List<Dashboard> dashboards) {
        return new DefaultDashboardsResponse(dashboards.stream().map(DashboardSummaryResponse::of).toList());
    }
}
