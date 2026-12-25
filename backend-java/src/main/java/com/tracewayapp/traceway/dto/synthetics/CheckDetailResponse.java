package com.tracewayapp.traceway.dto.synthetics;

import java.util.List;

/** A monitor and its latest incidents. */
public record CheckDetailResponse(CheckResponse check, List<CheckIncidentResponse> incidents) {}
