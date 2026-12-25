package com.tracewayapp.traceway.repositories.telemetry;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

/**
 * Which records of a browser session a timeline reads.
 *
 * @param sessionId in the canonical lowercase form every stored copy has
 * @param newest    keep the rows nearest the end when there are more than the limit, rather than those nearest the start
 */
public record Breadcrumbs(UUID projectId, String sessionId, Instant from, Instant to, int limit, boolean newest) {
    /** The most log records, and the most requests, one timeline read returns. */
    public static final int LIMIT = 2000;

    /**
     * The events that describe the SDK itself, or page metrics, rather than what the user did. The repositories leave them
     * out in SQL so they never use up the limit.
     */
    public static final List<String> SKIPPED_EVENTS = List.of("session.start", "session.end", "traceway.session.update",
            "traceway.trigger.fired", "traceway.capture.started", "traceway.config.applied", "traceway.collection.health",
            "browser.web_vital", "browser.resource_timing", "browser.navigation_timing", "browser.long_task",
            "browser.route_timing");

    /** The direction to read in, so that the limit keeps the rows asked for. */
    public String direction() {
        return newest ? "DESC" : "ASC";
    }

    /** The rows oldest first again. */
    public <T> List<T> chronological(List<T> rows) {
        return newest ? rows.reversed() : rows;
    }
}
