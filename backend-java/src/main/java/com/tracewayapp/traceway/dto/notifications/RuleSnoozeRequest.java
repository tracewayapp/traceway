package com.tracewayapp.traceway.dto.notifications;

/** How long a rule should be quiet; 0 or less ends it. */
public record RuleSnoozeRequest(int durationMinutes) {}
