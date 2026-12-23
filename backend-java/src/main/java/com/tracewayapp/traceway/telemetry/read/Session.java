package com.tracewayapp.traceway.telemetry.read;

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.tracewayapp.traceway.json.OmitEmpty;
import com.tracewayapp.traceway.telemetry.model.SessionRecordingReason;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * A session with its end worked out ({@link SessionEnd}).
 *
 * @param cutoffAt the last moment that belongs to the session; what an id reused later uploaded is left out
 */
public record Session(
        @OmitEmpty List<SessionRecordingReason> recordingReasons,
        UUID id,
        UUID projectId,
        Instant startedAt,
        @OmitEmpty Instant endedAt,
        long duration,
        String clientIP,
        Map<String, String> attributes,
        String appVersion,
        String serverName,
        @OmitEmpty String traceId,
        boolean hasRecording,
        @JsonIgnore Instant cutoffAt) {

    Session ending(Instant end, long lasted, boolean recorded, Instant cutoff) {
        return new Session(recordingReasons, id, projectId, startedAt, end, lasted, clientIP, attributes, appVersion, serverName,
                traceId, recorded, cutoff);
    }

    public Session withReasons(List<SessionRecordingReason> reasons) {
        return new Session(reasons, id, projectId, startedAt, endedAt, duration, clientIP, attributes, appVersion, serverName,
                traceId, hasRecording, cutoffAt);
    }
}
