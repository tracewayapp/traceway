package com.tracewayapp.traceway.models.telemetry.search;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

/**
 * Which logs a page, its volume strip and its charts are about. Empty text and 0 do not narrow.
 *
 * @param projectIds  usually one; every project of the organization for a whole trace
 * @param searchType  what {@code search} looks in: service, trace, or the body
 * @param traceId     the one trace the logs belong to
 * @param fields      the conditions on the other built-in fields, and the traces to leave out
 */
public record LogSearch(List<UUID> projectIds, Instant from, Instant to, String search, String searchType, int minSeverity,
                        String traceId, List<FieldCondition<LogField>> fields, List<Attribute> attributes) {

    /** {@code scope} is resource, scope or log. {@code exists} matches on the key alone. */
    public record Attribute(String scope, String key, String value, boolean exclude, boolean contains, boolean exists) {}

    /** The attribute a chart reads its numbers from. */
    public record Charted(LogSearch search, String scope, String key) {}

    public LogSearch in(List<UUID> projects) {
        return new LogSearch(projects, from, to, search, searchType, minSeverity, traceId, fields, attributes);
    }
}
