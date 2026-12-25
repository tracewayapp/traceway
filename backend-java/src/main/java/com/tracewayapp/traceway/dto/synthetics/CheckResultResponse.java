package com.tracewayapp.traceway.dto.synthetics;

import com.tracewayapp.traceway.models.synthetics.CheckResult;
import java.time.Instant;

/** One run in the history of a monitor. {@code tlsDaysRemaining} is -1 without a certificate. */
public record CheckResultResponse(int runId, String checkType, Instant recordedAt, Instant executedAt, String status,
        double latencyMs, int statusCode, String errorMessage, String executedBy, String screenshotKey, String outputKey,
        int tlsDaysRemaining) {

    public static CheckResultResponse of(CheckResult.Entry result) {
        return new CheckResultResponse(result.runId(), result.checkType(), result.recordedAt(), result.executedAt(),
                result.status(), result.latencyMs(), result.statusCode(), result.errorMessage(), result.executedBy(),
                result.screenshotKey(), result.outputKey(), result.tlsDaysRemaining());
    }
}
