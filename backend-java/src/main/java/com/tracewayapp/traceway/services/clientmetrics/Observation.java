package com.tracewayapp.traceway.services.clientmetrics;

import java.time.Instant;
import java.util.Map;

/** One measurement read from a performance event, with the attributes of the record's resource and its own. */
public record Observation(String name, double value, Instant at, Map<String, String> resource, Map<String, String> attributes) {}
