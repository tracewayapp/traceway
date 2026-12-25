package com.tracewayapp.traceway.models.telemetry;

import java.time.Instant;
import java.util.UUID;

/** A row of session_recording_reasons: a remote config trigger that recorded a session, as it was when it fired. */
public record SessionReason(UUID projectId, UUID sessionId, String triggerId, String revision, String name, String sequence, Instant firedAt) {}
