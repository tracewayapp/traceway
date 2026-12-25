package com.tracewayapp.traceway.dto.telemetry;

import com.tracewayapp.traceway.json.IntSize;
import jakarta.validation.constraints.NotEmpty;

/** Lets an endpoint take longer than others before it counts as slow. */
public record SlowThresholdRequest(@NotEmpty String endpoint, @IntSize(IntSize.Type.UINT32) long offsetMs, String reason) {}
