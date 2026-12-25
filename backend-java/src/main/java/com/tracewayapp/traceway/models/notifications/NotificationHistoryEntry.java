package com.tracewayapp.traceway.models.notifications;

import java.time.Instant;

/** One row of the notification history ({@code fired_notifications}). */
public record NotificationHistoryEntry(int ruleId, String ruleType, String ruleName, String channelType,
                                       String channelName, String severity, String subject, String body,
                                       String status, String errorMessage, String url, Instant createdAt) {}
