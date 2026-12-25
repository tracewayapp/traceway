package com.tracewayapp.traceway.dto.notifications;

import com.tracewayapp.traceway.json.OmitEmpty;
import com.tracewayapp.traceway.json.RawJson;
import com.tracewayapp.traceway.models.notifications.NotificationRule;
import com.tracewayapp.traceway.models.notifications.NotificationRuleWithChannel;
import java.time.Instant;
import java.util.UUID;
import org.jspecify.annotations.Nullable;

/** An alert rule. A list also says which channel it alerts, by name and type. */
public record NotificationRuleResponse(int id, UUID projectId, int channelId, String name, String ruleType,
        @Nullable RawJson config, boolean enabled, long cooldownMinutes, String severity, @Nullable Instant snoozedUntil,
        @Nullable Integer createdBy, Instant createdAt, Instant updatedAt, @OmitEmpty String channelName,
        @OmitEmpty String channelType) {

    public static NotificationRuleResponse of(NotificationRule rule) {
        return new NotificationRuleResponse(rule.id(), rule.projectId(), rule.channelId(), rule.name(), rule.ruleType(),
                rule.config(), rule.enabled(), rule.cooldownMinutes(), rule.severity(), rule.snoozedUntil(), rule.createdBy(),
                rule.createdAt(), rule.updatedAt(), "", "");
    }

    public static NotificationRuleResponse of(NotificationRuleWithChannel rule) {
        return new NotificationRuleResponse(rule.id(), rule.projectId(), rule.channelId(), rule.name(), rule.ruleType(),
                rule.config(), rule.enabled(), rule.cooldownMinutes(), rule.severity(), rule.snoozedUntil(), rule.createdBy(),
                rule.createdAt(), rule.updatedAt(), rule.channelName(), rule.channelType());
    }
}
