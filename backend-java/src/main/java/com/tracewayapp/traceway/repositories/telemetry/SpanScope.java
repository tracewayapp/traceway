package com.tracewayapp.traceway.repositories.telemetry;

import java.time.Instant;
import java.util.Collection;
import java.util.UUID;

/** The spans of several projects in a time range; both ends are included. */
public record SpanScope(Collection<UUID> projectIds, Instant from, Instant to) {
    /** The span is one that other services or producers call. */
    static final String ENTERS_SERVICE = "span_kind IN (2, 5)";
    /** 1 for a span that failed. */
    static final String FAILED = "CASE WHEN status_code = 2 THEN 1 ELSE 0 END";

    Sql where() {
        return Sql.of("project_id IN ").addIn(projectIds).add(" AND recorded_at >= ? AND recorded_at <= ?", from, to);
    }

    /** As {@link #where()}, for the spans of these traces only. */
    Sql where(SpanStats store, Collection<String> traceIds) {
        return where().add(" AND ").add(store.inTraces(projectIds, traceIds));
    }
}
