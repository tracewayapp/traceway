package com.tracewayapp.traceway.dto.dashboards;

/** Says that the dashboard is shown where the request wants it. */
public record AppliedResponse(boolean applied) {
    public static final AppliedResponse DONE = new AppliedResponse(true);
}
