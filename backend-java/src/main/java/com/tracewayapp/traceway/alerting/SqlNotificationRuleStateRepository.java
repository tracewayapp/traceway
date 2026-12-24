package com.tracewayapp.traceway.alerting;

import com.tracewayapp.traceway.alerting.AlertModels.NotificationRuleState;
import jakarta.inject.Inject;
import jakarta.inject.Singleton;
import java.time.Instant;
import java.util.Optional;
import org.jdbi.v3.core.Handle;

/** SQLite and PostgreSQL. */
@Singleton
final class SqlNotificationRuleStateRepository implements NotificationRuleStateRepository {
    @Inject
    SqlNotificationRuleStateRepository() {
}

    @Override
    public Optional<NotificationRuleState> find(Handle tx, int ruleId) {
        return tx.createQuery("SELECT id, rule_id, firing, since, updated_at, detail FROM notification_rule_states"
                + " WHERE rule_id = :rule_id").bind("rule_id", ruleId).mapTo(NotificationRuleState.class).findFirst();
    }

    /** True when the rule changed state, so of two instances only one notifies. */
    @Override
    public boolean transition(Handle tx, int ruleId, boolean firing, Instant now) {
        Instant since = firing ? now : null;
        return tx.createUpdate("UPDATE notification_rule_states SET firing = :firing, since = :since, updated_at = :now"
                        + " WHERE rule_id = :rule_id AND firing <> :firing")
                .bind("firing", firing).bind("since", since).bind("now", now).bind("rule_id", ruleId).execute() > 0
                || tx.createUpdate("INSERT INTO notification_rule_states (rule_id, firing, since, updated_at)"
                        + " VALUES (:rule_id, :firing, :since, :now) ON CONFLICT(rule_id) DO NOTHING")
                .bind("firing", firing).bind("since", since).bind("now", now).bind("rule_id", ruleId).execute() > 0;
    }

    /**
     * Replaces what a rule remembers about its last notifications, but only while it still reads {@code previous}. Two
     * instances evaluating the same rule both try; one swap applies, and only that instance notifies.
     */
    @Override
    public boolean swapDetail(Handle tx, int ruleId, String previous, String next, Instant now) {
        boolean changed = tx.createUpdate("UPDATE notification_rule_states SET detail = :next, updated_at = :now"
                        + " WHERE rule_id = :rule_id AND detail = :previous")
                .bind("next", next).bind("now", now).bind("rule_id", ruleId).bind("previous", previous).execute() > 0;
        if (changed || !previous.isEmpty()) {
            return changed;
        }
        return tx.createUpdate("INSERT INTO notification_rule_states (rule_id, firing, updated_at, detail)"
                        + " VALUES (:rule_id, :firing, :now, :next) ON CONFLICT(rule_id) DO NOTHING")
                .bind("rule_id", ruleId).bind("firing", false).bind("now", now).bind("next", next).execute() > 0;
    }

    @Override
    public void delete(Handle tx, int ruleId) {
        tx.createUpdate("DELETE FROM notification_rule_states WHERE rule_id = :rule_id").bind("rule_id", ruleId).execute();
    }
}
