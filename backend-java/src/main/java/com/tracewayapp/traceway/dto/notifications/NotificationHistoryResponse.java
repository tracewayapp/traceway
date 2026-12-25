package com.tracewayapp.traceway.dto.notifications;

import com.tracewayapp.traceway.models.notifications.NotificationHistoryEntry;
import java.time.Instant;

/** One notification that was sent, or could not be. */
public record NotificationHistoryResponse(int ruleId, String ruleType, String ruleName, String channelType, String channelName,
        String severity, String subject, String body, String status, String errorMessage, String url, Instant createdAt) {

    public static NotificationHistoryResponse of(NotificationHistoryEntry entry) {
        return new NotificationHistoryResponse(entry.ruleId(), entry.ruleType(), entry.ruleName(), entry.channelType(),
                entry.channelName(), entry.severity(), entry.subject(), entry.body(), entry.status(), entry.errorMessage(),
                entry.url(), entry.createdAt());
    }
}
