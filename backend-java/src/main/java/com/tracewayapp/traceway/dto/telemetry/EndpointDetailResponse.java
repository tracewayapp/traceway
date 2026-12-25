package com.tracewayapp.traceway.dto.telemetry;

import com.fasterxml.jackson.annotation.JsonUnwrapped;

/** One request with everything that happened during it. */
public record EndpointDetailResponse(EndpointResponse endpoint, @JsonUnwrapped OccurrenceResponse occurrence) {}
