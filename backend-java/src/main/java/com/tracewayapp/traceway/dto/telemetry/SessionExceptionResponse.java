package com.tracewayapp.traceway.dto.telemetry;

import com.tracewayapp.traceway.models.telemetry.ExceptionStackTrace;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.UUID;

/** An error or a message beside the session it was reported in. */
public record SessionExceptionResponse(UUID id, String exceptionHash, String stackTrace, Instant recordedAt, boolean isMessage) {
    public static SessionExceptionResponse of(ExceptionStackTrace exception) {
        return new SessionExceptionResponse(exception.id(), exception.exceptionHash(), exception.stackTrace(),
                exception.recordedAt().truncatedTo(ChronoUnit.SECONDS), exception.isMessage());
    }
}
