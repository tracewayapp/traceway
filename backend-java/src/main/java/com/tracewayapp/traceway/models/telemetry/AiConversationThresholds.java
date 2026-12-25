package com.tracewayapp.traceway.models.telemetry;

/** Above these a conversation stands out: the 95th percentiles over every conversation of the range. */
public record AiConversationThresholds(double p95Cost, double p95Turns) {}
