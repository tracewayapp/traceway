package com.tracewayapp.traceway.dto.telemetry;

import com.tracewayapp.traceway.json.OmitEmpty;
import com.tracewayapp.traceway.models.telemetry.ExceptionStackTrace;
import java.time.Instant;
import java.util.Map;
import java.util.UUID;
import org.jspecify.annotations.Nullable;

/** One occurrence of an issue. */
public record ExceptionResponse(UUID id, UUID projectId, String traceId, String spanId, String traceType, String exceptionHash,
        String stackTrace, Instant recordedAt, @Nullable Map<String, String> attributes, String appVersion, String serverName,
        boolean isMessage, @OmitEmpty @Nullable UUID sessionId) {

    public static ExceptionResponse of(ExceptionStackTrace exception) {
        return new ExceptionResponse(exception.id(), exception.projectId(), exception.traceId(), exception.spanId(),
                exception.traceType(), exception.exceptionHash(), exception.stackTrace(), exception.recordedAt(),
                exception.attributes(), exception.appVersion(), exception.serverName(), exception.isMessage(),
                exception.sessionId());
    }
}
