package com.tracewayapp.traceway.models.telemetry;

import com.fasterxml.jackson.annotation.JsonProperty;

/** What a profile measures. A gauge is a moment, such as the memory in use, and is never added up over time. */
public record ProfileType(String type, String unit, @JsonProperty("isGauge") boolean gauge) {}
