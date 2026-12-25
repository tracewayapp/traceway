package com.tracewayapp.traceway.dto.telemetry;

import java.time.Instant;
import org.jspecify.annotations.Nullable;

/** @param recordedAt when about the trace ran, now when it is missing */
public record DistributedTraceRequest(@Nullable Instant recordedAt) {}
