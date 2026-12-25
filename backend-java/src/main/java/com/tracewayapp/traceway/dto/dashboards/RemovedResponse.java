package com.tracewayapp.traceway.dto.dashboards;

/** Says that the project no longer shows the dashboard. */
public record RemovedResponse(boolean removed) {
    public static final RemovedResponse DONE = new RemovedResponse(true);
}
