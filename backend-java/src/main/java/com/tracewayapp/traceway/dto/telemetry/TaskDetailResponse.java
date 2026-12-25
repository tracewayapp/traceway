package com.tracewayapp.traceway.dto.telemetry;

import com.fasterxml.jackson.annotation.JsonUnwrapped;

/** One run of a task with everything that happened during it. */
public record TaskDetailResponse(TaskResponse task, @JsonUnwrapped OccurrenceResponse occurrence) {}
