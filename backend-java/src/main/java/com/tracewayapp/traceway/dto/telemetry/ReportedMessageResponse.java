package com.tracewayapp.traceway.dto.telemetry;

import com.tracewayapp.traceway.json.OmitEmpty;
import com.tracewayapp.traceway.models.telemetry.ExceptionStackTrace;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Map;
import java.util.UUID;

/** A message that was reported during a request or a task. */
public record ReportedMessageResponse(UUID id, String exceptionHash, String stackTrace, Instant recordedAt,
        @OmitEmpty Map<String, String> attributes) {
    public static ReportedMessageResponse of(ExceptionStackTrace message) {
        return new ReportedMessageResponse(message.id(), message.exceptionHash(), message.stackTrace(),
                message.recordedAt().truncatedTo(ChronoUnit.SECONDS), message.attributes());
    }
}
