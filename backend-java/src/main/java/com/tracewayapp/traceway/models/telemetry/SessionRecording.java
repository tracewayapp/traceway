package com.tracewayapp.traceway.models.telemetry;

import java.time.Instant;
import java.util.UUID;

/** A row of session_recordings: where one replay segment is stored. */
public record SessionRecording(
        UUID id,
        UUID projectId,
        UUID exceptionId,
        UUID sessionId,
        int segmentIndex,
        String filePath,
        Instant recordedAt,
        Instant endedAt) {}
