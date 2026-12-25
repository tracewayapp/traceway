package com.tracewayapp.traceway.models.telemetry;

import java.time.Instant;

/** A remote config trigger that recorded a session, as it was when it fired. */
public record RecordingReason(String triggerId, String name, String sequence, String revision, Instant firedAt) {}
