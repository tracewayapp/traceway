package com.tracewayapp.traceway.models.telemetry;

import com.fasterxml.jackson.annotation.JsonProperty;
import java.time.Instant;
import java.util.List;

/** One type of profile of one service in a list, with a small chart of its values. */
public record ProfileGroup(String serviceName, String type, String unit, @JsonProperty("isGauge") boolean gauge,
        long profileCount, long sampleCount, long totalValue, Instant lastSeen, List<Double> sparkline) {}
