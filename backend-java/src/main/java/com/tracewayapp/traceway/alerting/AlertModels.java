package com.tracewayapp.traceway.alerting;

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.tracewayapp.traceway.json.RawJson;
import java.time.Instant;
import java.util.UUID;

/** {@code models/notification.model.go}. */
public final class AlertModels {
    private AlertModels() {}

    public record NotificationChannel(int id, UUID projectId, String name, String channelType, RawJson config,
                                      boolean enabled, Integer createdBy, Instant createdAt, Instant updatedAt) {}

    public record NotificationRule(int id, UUID projectId, int channelId, String name, String ruleType, RawJson config,
                                   boolean enabled, long cooldownMinutes, String severity, Instant snoozedUntil,
                                   Integer createdBy, Instant createdAt, Instant updatedAt) {
        public NotificationRule withEnabled(boolean on) {
            return new NotificationRule(id, projectId, channelId, name, ruleType, config, on, cooldownMinutes, severity,
                    snoozedUntil, createdBy, createdAt, updatedAt);
        }

        public NotificationRule withSnoozedUntil(Instant until) {
            return new NotificationRule(id, projectId, channelId, name, ruleType, config, enabled, cooldownMinutes,
                    severity, until, createdBy, createdAt, updatedAt);
        }
    }

    public record NotificationRuleWithChannel(int id, UUID projectId, int channelId, String name, String ruleType,
                                              RawJson config, boolean enabled, long cooldownMinutes, String severity,
                                              Instant snoozedUntil, Integer createdBy, Instant createdAt,
                                              Instant updatedAt, String channelName, String channelType) {
        boolean snoozed(Instant now) {
            return snoozedUntil != null && snoozedUntil.isAfter(now);
        }
    }

    /**
     * An alert a rule sent and has not yet closed, keyed by the alert's dedup token, which also names its escalation
     * page. {@code silentSince} is set while the alert's subject reports no data; the rule's cooldown is measured from
     * {@code lastNotifiedAt}, so a restart or another instance does not send it again.
     */
    public record NotificationRuleFiring(int id, int ruleId, String token, Instant since, Instant silentSince,
                                         Instant lastNotifiedAt) {
        /** Falls back to when the alert opened for rows written before {@code last_notified_at} existed. */
        Instant notifiedAt() {
            return lastNotifiedAt != null ? lastNotifiedAt : since;
        }
    }

    public record NotificationRuleState(int id, int ruleId, boolean firing, Instant since, Instant updatedAt,
                                        @JsonIgnore String detail) {}

    /** One row of the notification history ({@code fired_notifications}). */
    public record NotificationHistoryEntry(int ruleId, String ruleType, String ruleName, String channelType,
                                           String channelName, String severity, String subject, String body,
                                           String status, String errorMessage, String url, Instant createdAt) {}

    /** {@code telemetry.FiredNotification}. */
    public record FiredNotification(UUID projectId, int ruleId, String ruleType, String ruleName, String channelType,
                                    String channelName, String severity, String subject, String body, String status,
                                    String errorMsg, String endpoint, String url, Instant firedAt) {}
}
