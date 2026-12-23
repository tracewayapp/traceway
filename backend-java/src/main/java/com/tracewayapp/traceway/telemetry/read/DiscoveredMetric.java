package com.tracewayapp.traceway.telemetry.read;

import com.tracewayapp.traceway.json.OmitEmpty;
import java.util.List;

/** A metric a project sent, with the tags its rows carry. */
public record DiscoveredMetric(String name, List<String> tagKeys, @OmitEmpty String metricType, @OmitEmpty String unit) {}
