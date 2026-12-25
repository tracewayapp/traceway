package com.tracewayapp.traceway.repositories.telemetry;

import com.tracewayapp.traceway.models.telemetry.GraphStatus;
import java.util.Map;

/**
 * The attributes of one span.
 *
 * @param values  null when the span has none or they were left out
 * @param omitted why they were left out, one of the {@link GraphStatus} reasons; null when they were not
 * @param bytes   how much they take of the budget of a graph read
 */
public record SpanAttributes(Map<String, String> values, String omitted, long bytes) {
    static final SpanAttributes NONE = new SpanAttributes(null, null, 0);

    static SpanAttributes omitted(String reason) {
        return new SpanAttributes(null, reason, 0);
    }
}
