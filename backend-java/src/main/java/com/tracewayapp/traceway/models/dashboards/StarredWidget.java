package com.tracewayapp.traceway.models.dashboards;

import java.time.Instant;
import java.util.UUID;

public record StarredWidget(int id, UUID projectId, int dashboardId, String widgetId, int position, int colSpan,
                            String size, Instant createdAt) {
    public StarredWidget at(int position) {
        return new StarredWidget(id, projectId, dashboardId, widgetId, position, colSpan, size, createdAt);
    }

    public StarredWidget sized(int colSpan, String size) {
        return new StarredWidget(id, projectId, dashboardId, widgetId, position, colSpan, size, createdAt);
    }
}
