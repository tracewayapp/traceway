package com.tracewayapp.traceway.dto.telemetry;

import com.tracewayapp.traceway.models.telemetry.ExceptionStackTrace;
import java.time.Instant;
import java.time.temporal.ChronoUnit;

/** An exception beside the request or task it was thrown in. */
public record ThrownExceptionResponse(String exceptionHash, String stackTrace, Instant recordedAt) {
    public static ThrownExceptionResponse of(ExceptionStackTrace exception) {
        return new ThrownExceptionResponse(exception.exceptionHash(), exception.stackTrace(),
                exception.recordedAt().truncatedTo(ChronoUnit.SECONDS));
    }
}
