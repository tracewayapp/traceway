package com.tracewayapp.traceway.models.notifications;

import com.tracewayapp.traceway.json.RawJson;
import java.time.Instant;
import java.util.UUID;
import org.jspecify.annotations.Nullable;

/** An alert rule with the channel it alerts. */
public record NotificationRuleWithChannel(int id, UUID projectId, int channelId, String name, String ruleType,
        @Nullable RawJson config, boolean enabled, long cooldownMinutes, String severity, @Nullable Instant snoozedUntil,
        @Nullable Integer createdBy, Instant createdAt, Instant updatedAt, String channelName, String channelType) {

    public NotificationRule rule() {
        return new NotificationRule(id, projectId, channelId, name, ruleType, config, enabled, cooldownMinutes, severity,
                snoozedUntil, createdBy, createdAt, updatedAt);
    }

    public boolean snoozed(Instant now) {
        return snoozedUntil != null && snoozedUntil.isAfter(now);
    }

    public boolean opensPages() {
        return channelType.equals(NotificationChannel.ESCALATION);
    }
}
