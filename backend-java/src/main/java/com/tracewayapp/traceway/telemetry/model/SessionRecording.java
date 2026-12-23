package com.tracewayapp.traceway.telemetry.model;

import com.tracewayapp.traceway.json.OmitEmpty;

import java.time.Instant;
import java.util.UUID;

/** A row of session_recordings: where one replay segment is stored. */
public record SessionRecording(
        UUID id,
        UUID projectId,
        UUID exceptionId,
        @OmitEmpty UUID sessionId,
        int segmentIndex,
        String filePath,
        Instant recordedAt,
        @OmitEmpty Instant endedAt) {}
