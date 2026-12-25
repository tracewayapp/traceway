package com.tracewayapp.traceway.dto.synthetics;

import com.tracewayapp.traceway.models.synthetics.CheckStatus;
import com.tracewayapp.traceway.validation.OneOf;

/** What a runner found. Only a failed run comes with a screenshot and the end of the output. */
public record RunnerResultRequest(
        @OneOf(value = {CheckStatus.UP, CheckStatus.DOWN}, message = "Status must be up or down.")
        String status,
        double latencyMs,
        String errorMessage,
        String screenshotBase64,
        String outputTail) {}
