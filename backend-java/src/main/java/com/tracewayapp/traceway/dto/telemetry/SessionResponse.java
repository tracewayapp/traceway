package com.tracewayapp.traceway.dto.telemetry;

import com.tracewayapp.traceway.json.OmitEmpty;
import com.tracewayapp.traceway.models.telemetry.RecordingReason;
import com.tracewayapp.traceway.models.telemetry.Session;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.jspecify.annotations.Nullable;

/**
 * A visit to a web page or an app; {@code duration} is in nanoseconds.
 *
 * @param endedAt null while it is live
 */
public record SessionResponse(@OmitEmpty @Nullable List<RecordingReason> recordingReasons, UUID id, UUID projectId,
        Instant startedAt, @OmitEmpty @Nullable Instant endedAt, long duration, String clientIP,
        @Nullable Map<String, String> attributes, String appVersion, String serverName, @OmitEmpty String traceId,
        boolean hasRecording) {

    public static SessionResponse of(Session session) {
        return new SessionResponse(session.recordingReasons(), session.id(), session.projectId(), session.startedAt(),
                session.endedAt(), session.duration(), session.clientIP(), session.attributes(), session.appVersion(),
                session.serverName(), session.traceId(), session.hasRecording());
    }
}
