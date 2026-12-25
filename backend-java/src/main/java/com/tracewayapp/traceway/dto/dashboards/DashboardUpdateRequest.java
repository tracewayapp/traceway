package com.tracewayapp.traceway.dto.dashboards;

import com.tracewayapp.traceway.json.KeepNull;
import com.tracewayapp.traceway.json.RawJson;

/** What changes about a dashboard. A field that is left out or null stays as it is. */
public record DashboardUpdateRequest(@KeepNull String name, @KeepNull String description, @KeepNull RawJson definition) {
    private static final String NULL = "null";

    public DashboardUpdateRequest {
        definition = definition == null || definition.text().equals(NULL) ? null : definition;
    }
}
