package com.tracewayapp.traceway.telemetry.read;

import java.time.Instant;

/** A remote config trigger that recorded a session, as it was when it fired ({@code models.SessionRecordingReason}). */
public record RecordingReason(String triggerId, String name, String sequence, String revision, Instant firedAt) {}
