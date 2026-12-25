package com.tracewayapp.traceway.models.telemetry;

/** How many milliseconds an endpoint may take longer than others before it counts as slow, and why. */
public record SlowThreshold(long offsetMs, String reason) {
    public static final SlowThreshold NONE = new SlowThreshold(0, "");
}
