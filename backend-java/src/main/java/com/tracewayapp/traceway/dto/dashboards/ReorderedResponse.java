package com.tracewayapp.traceway.dto.dashboards;

/** Says that the new order is saved. */
public record ReorderedResponse(boolean reordered) {
    public static final ReorderedResponse DONE = new ReorderedResponse(true);
}
