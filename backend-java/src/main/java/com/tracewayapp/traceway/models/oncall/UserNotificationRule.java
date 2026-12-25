package com.tracewayapp.traceway.models.oncall;

import java.time.Instant;

/** One step of how a user wants to be reached for pages of an {@link Urgency}. */
public record UserNotificationRule(int id, int userId, String urgency, int position, int delayMinutes, int contactMethodId,
        Instant createdAt) {}
