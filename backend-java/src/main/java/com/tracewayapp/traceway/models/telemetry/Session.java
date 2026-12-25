package com.tracewayapp.traceway.models.telemetry;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * A session with its end worked out.
 *
 * @param cutoffAt the last moment that belongs to the session; what an id reused later uploaded is left out
 */
public record Session(
        List<RecordingReason> recordingReasons,
        UUID id,
        UUID projectId,
        Instant startedAt,
        Instant endedAt,
        long duration,
        String clientIP,
        Map<String, String> attributes,
        String appVersion,
        String serverName,
        String traceId,
        boolean hasRecording,
        Instant cutoffAt) {

    public Session ending(Instant end, long lasted, boolean recorded, Instant cutoff) {
        return new Session(recordingReasons, id, projectId, startedAt, end, lasted, clientIP, attributes, appVersion, serverName,
                traceId, recorded, cutoff);
    }

    public Session withReasons(List<RecordingReason> reasons) {
        return new Session(reasons, id, projectId, startedAt, endedAt, duration, clientIP, attributes, appVersion, serverName,
                traceId, hasRecording, cutoffAt);
    }
}
