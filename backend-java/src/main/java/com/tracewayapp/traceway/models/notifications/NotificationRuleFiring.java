package com.tracewayapp.traceway.models.notifications;

import java.time.Instant;

/**
 * An alert a rule sent and has not yet closed, keyed by the alert's dedup token, which also names its escalation
 * page. {@code silentSince} is set while the alert's subject reports no data; the rule's cooldown is measured from
 * {@code lastNotifiedAt}, so a restart or another instance does not send it again.
 */
public record NotificationRuleFiring(int id, int ruleId, String token, Instant since, Instant silentSince,
                                     Instant lastNotifiedAt) {
    /** Falls back to when the alert opened for rows written before {@code last_notified_at} existed. */
    public Instant notifiedAt() {
        return lastNotifiedAt != null ? lastNotifiedAt : since;
    }
}
