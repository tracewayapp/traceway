package com.tracewayapp.traceway.models.telemetry.search;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

/**
 * Which logs a page, its volume strip and its charts are about. Empty fields do not narrow.
 *
 * @param projectIds  usually one; every project of the organization for a whole trace
 * @param searchType  what {@code search} looks in: service, trace, or the body
 */
public record LogSearch(List<UUID> projectIds, Instant from, Instant to, String search, String searchType, int minSeverity,
                        String serviceName, String traceId, String spanId, String scopeName, String body,
                        List<Attribute> attributes) {

    /** {@code scope} is resource, scope or log. {@code exists} matches on the key alone. */
    public record Attribute(String scope, String key, String value, boolean exclude, boolean contains, boolean exists) {}

    /** The attribute a chart reads its numbers from. */
    public record Charted(LogSearch search, String scope, String key) {}
}
