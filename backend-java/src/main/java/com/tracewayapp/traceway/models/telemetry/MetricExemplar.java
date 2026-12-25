package com.tracewayapp.traceway.models.telemetry;

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.tracewayapp.traceway.json.OmitEmpty;
import java.time.Instant;
import java.util.Map;
import java.util.UUID;

/**
 * Points from a bad value to the session it came from.
 *
 * @param target the element behind a slow paint or interaction, when the client knows it
 */
public record MetricExemplar(
        @JsonIgnore UUID projectId,
        String name,
        Instant recordedAt,
        Map<String, String> dims,
        double value,
        String sessionId,
        @OmitEmpty String target) {}
