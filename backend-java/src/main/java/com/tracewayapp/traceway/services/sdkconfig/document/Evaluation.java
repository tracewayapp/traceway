package com.tracewayapp.traceway.services.sdkconfig.document;

import java.util.List;

/** The document one client gets, and the rules and captures it came from. */
public record Evaluation(Settings settings, List<String> matchedRules, List<String> matchedCaptures) {
    /** The longest a client under a capture may take to notice that it was cancelled or extended. */
    static final long CAPTURE_HEARTBEAT_SECONDS = 60;

    /** The poll interval this client is told, given the configured one. */
    public long heartbeatSeconds(long configured) {
        return matchedCaptures.isEmpty() ? configured : Math.min(configured, CAPTURE_HEARTBEAT_SECONDS);
    }
}
