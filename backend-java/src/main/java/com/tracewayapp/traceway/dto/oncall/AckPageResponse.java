package com.tracewayapp.traceway.dto.oncall;

import java.time.Instant;
import org.jspecify.annotations.Nullable;

/** What somebody sees who opened the link of a page without signing in. */
public record AckPageResponse(String subject, String body, String severity, String urgency, String status, String ruleName,
        String projectName, int eventCount, Instant lastEventAt, Instant createdAt, @Nullable Instant acknowledgedAt,
        @Nullable String acknowledgedByName) {}
