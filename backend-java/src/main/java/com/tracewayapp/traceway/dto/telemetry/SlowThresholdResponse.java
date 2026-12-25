package com.tracewayapp.traceway.dto.telemetry;

import com.tracewayapp.traceway.models.telemetry.SlowThreshold;

/** How much longer than others an endpoint may take. */
public record SlowThresholdResponse(long offsetMs, String reason) {
    public static SlowThresholdResponse of(SlowThreshold threshold) {
        return new SlowThresholdResponse(threshold.offsetMs(), threshold.reason());
    }
}
