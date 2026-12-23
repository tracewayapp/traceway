package com.tracewayapp.traceway.alerting;

import com.tracewayapp.traceway.alerting.AlertModels.NotificationRuleState;
import com.tracewayapp.traceway.db.Repositories;
import java.time.Instant;
import java.util.Optional;
import org.jdbi.v3.core.Handle;

public interface NotificationRuleStateRepository {
    static NotificationRuleStateRepository get() {
        return Repositories.get(NotificationRuleStateRepository.class);
    }

    Optional<NotificationRuleState> find(Handle tx, int ruleId);

    /** True when the rule changed state, so of two instances only one notifies. */
    boolean transition(Handle tx, int ruleId, boolean firing, Instant now);

    /**
     * Replaces what a rule remembers about its last notifications, but only while it still reads {@code previous}. Two
     * instances evaluating the same rule both try; one swap applies, and only that instance notifies.
     */
    boolean swapDetail(Handle tx, int ruleId, String previous, String next, Instant now);

    void delete(Handle tx, int ruleId);
}
