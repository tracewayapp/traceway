package com.tracewayapp.traceway.alerting;

import com.tracewayapp.traceway.alerting.AlertModels.NotificationRuleFiring;
import com.tracewayapp.traceway.db.Repositories;
import java.time.Instant;
import java.util.List;
import org.jdbi.v3.core.Handle;

public interface NotificationRuleFiringRepository {
    static NotificationRuleFiringRepository get() {
        return Repositories.get(NotificationRuleFiringRepository.class);
    }

    List<NotificationRuleFiring> findByRule(Handle tx, int ruleId);

    /** True when this call opened the alert, so of two instances only one sends it. Opening starts its cooldown. */
    boolean insert(Handle tx, int ruleId, String token, Instant now);

    /** True when this call closed the alert, so only one instance sends the notice that closes it. */
    boolean delete(Handle tx, int ruleId, String token);

    void setSilentSince(Handle tx, int ruleId, String token, Instant silentSince);

    /** Restarts the cooldown of an open alert that was sent again. */
    void markNotified(Handle tx, int ruleId, String token, Instant now);

    void deleteByRule(Handle tx, int ruleId);
}
