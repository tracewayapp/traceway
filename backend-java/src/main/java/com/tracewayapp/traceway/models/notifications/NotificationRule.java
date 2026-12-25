package com.tracewayapp.traceway.models.notifications;

import com.tracewayapp.traceway.json.RawJson;
import java.time.Instant;
import java.util.UUID;
import org.jspecify.annotations.Nullable;

/** When to alert, and through which channel. What {@code config} holds depends on the type of the rule. */
public record NotificationRule(int id, UUID projectId, int channelId, String name, String ruleType, @Nullable RawJson config,
                               boolean enabled, long cooldownMinutes, String severity, @Nullable Instant snoozedUntil,
                               @Nullable Integer createdBy, Instant createdAt, Instant updatedAt) {

    public static NotificationRule created(UUID projectId, int channelId, String name, String ruleType, @Nullable RawJson config,
            long cooldownMinutes, String severity, int createdBy) {
        Instant now = Instant.now();
        return new NotificationRule(0, projectId, channelId, name, ruleType, config, true, cooldownMinutes, severity, null,
                createdBy, now, now);
    }

    public NotificationRule withId(int id) {
        return new NotificationRule(id, projectId, channelId, name, ruleType, config, enabled, cooldownMinutes, severity,
                snoozedUntil, createdBy, createdAt, updatedAt);
    }

    public NotificationRule edited(int channelId, String name, String ruleType, @Nullable RawJson config, long cooldownMinutes,
            String severity) {
        return new NotificationRule(id, projectId, channelId, name, ruleType, config, enabled, cooldownMinutes, severity,
                snoozedUntil, createdBy, createdAt, Instant.now());
    }

    public NotificationRule withEnabled(boolean on) {
        return new NotificationRule(id, projectId, channelId, name, ruleType, config, on, cooldownMinutes, severity,
                snoozedUntil, createdBy, createdAt, updatedAt);
    }

    public NotificationRule withSnoozedUntil(@Nullable Instant until) {
        return new NotificationRule(id, projectId, channelId, name, ruleType, config, enabled, cooldownMinutes,
                severity, until, createdBy, createdAt, updatedAt);
    }

    /** Whether both alert about the same thing in the same place, so that what fired under one still counts for the other. */
    public boolean watchesTheSameAs(NotificationRule other) {
        return ruleType.equals(other.ruleType) && channelId == other.channelId && RawJson.sameValue(config, other.config);
    }
}
