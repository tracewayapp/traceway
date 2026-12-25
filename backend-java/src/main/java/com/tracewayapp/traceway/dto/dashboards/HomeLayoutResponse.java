package com.tracewayapp.traceway.dto.dashboards;

import com.tracewayapp.traceway.models.dashboards.StarredWidget;
import java.time.Instant;
import java.util.UUID;

/** The place of a starred widget on the home page of a project. */
public record HomeLayoutResponse(int id, UUID projectId, int dashboardId, String widgetId, int position, int colSpan,
        String size, Instant createdAt) {

    public static HomeLayoutResponse of(StarredWidget starred) {
        return new HomeLayoutResponse(starred.id(), starred.projectId(), starred.dashboardId(), starred.widgetId(),
                starred.position(), starred.colSpan(), starred.size(), starred.createdAt());
    }
}
