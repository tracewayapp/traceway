package com.tracewayapp.traceway.models.telemetry;

import java.time.Instant;

/** The good and total events of one time slice of a service level indicator. */
public record SliBucket(Instant bucket, long good, long total) {}
