package com.tracewayapp.traceway.models.telemetry.search;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

/**
 * What the span explorer looks for. Empty text, null and 0 do not narrow; the range is required.
 *
 * @param minDuration in nanoseconds
 */
public record SpanSearch(UUID projectId, Instant from, Instant to, String service, String name, String traceId, Integer kind,
                         Integer status, long minDuration, long maxDuration, List<Attribute> attributes) {
    public static final int MAX_ATTRIBUTES = 10;

    /** {@code exists} matches on the key alone; {@code exclude} also keeps spans without the attribute. */
    public record Attribute(String key, String value, boolean exclude, boolean contains, boolean exists) {}
}
