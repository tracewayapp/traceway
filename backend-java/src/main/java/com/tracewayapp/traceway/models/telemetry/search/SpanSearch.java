package com.tracewayapp.traceway.models.telemetry.search;

import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.stream.Stream;

/**
 * What the span explorer looks for. Empty text and 0 do not narrow; the range is required.
 *
 * @param traceId     the one trace the spans belong to
 * @param minDuration in nanoseconds
 * @param fields      the conditions on the other built-in fields, and the traces to leave out
 */
public record SpanSearch(UUID projectId, Instant from, Instant to, String name, String traceId, long minDuration,
                         long maxDuration, List<FieldCondition<SpanField>> fields, List<Attribute> attributes) {
    public static final int MAX_ATTRIBUTES = 10;

    /** {@code exists} matches on the key alone; {@code exclude} also keeps spans without the attribute. */
    public record Attribute(String key, String value, boolean exclude, boolean contains, boolean exists) {}

    public boolean isNarrowedBy(SpanField field) {
        return fields.stream().anyMatch(condition -> condition.field() == field);
    }

    /** Leaves out the spans without the attribute. */
    public SpanSearch carrying(String key) {
        return new SpanSearch(projectId, from, to, name, traceId, minDuration, maxDuration, fields,
                Stream.concat(attributes.stream(), Stream.of(new Attribute(key, "", false, false, true))).toList());
    }
}
