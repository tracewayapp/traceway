package com.tracewayapp.traceway.repositories.transactional;

import com.tracewayapp.traceway.models.notifications.NotificationRuleState;
import java.time.Instant;
import java.util.Optional;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/** Which SLO rules are firing. */
@Repository
public class NotificationRuleStateRepository {
    private final JdbcClient jdbc;

    NotificationRuleStateRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    public Optional<NotificationRuleState> find(int ruleId) {
        return jdbc.sql("SELECT id, rule_id, firing, since, updated_at, detail FROM notification_rule_states"
                + " WHERE rule_id = :rule_id").param("rule_id", ruleId).query(NotificationRuleState.class).optional();
    }

    /** True when the rule changed state, so of two instances only one notifies. */
    public boolean transition(int ruleId, boolean firing, Instant now) {
        Instant since = firing ? now : null;
        return jdbc.sql("UPDATE notification_rule_states SET firing = :firing, since = :since, updated_at = :now"
                        + " WHERE rule_id = :rule_id AND firing <> :firing")
                .param("firing", firing).param("since", since).param("now", now).param("rule_id", ruleId).update() > 0
                || jdbc.sql("INSERT INTO notification_rule_states (rule_id, firing, since, updated_at)"
                        + " VALUES (:rule_id, :firing, :since, :now) ON CONFLICT(rule_id) DO NOTHING")
                .param("firing", firing).param("since", since).param("now", now).param("rule_id", ruleId).update() > 0;
    }

    /**
     * Replaces what a rule remembers about its last notifications, but only while it still reads {@code previous}. Two
     * instances evaluating the same rule both try; one swap applies, and only that instance notifies.
     */
    public boolean swapDetail(int ruleId, String previous, String next, Instant now) {
        boolean changed = jdbc.sql("UPDATE notification_rule_states SET detail = :next, updated_at = :now"
                        + " WHERE rule_id = :rule_id AND detail = :previous")
                .param("next", next).param("now", now).param("rule_id", ruleId).param("previous", previous).update() > 0;
        if (changed || !previous.isEmpty()) {
            return changed;
        }
        return jdbc.sql("INSERT INTO notification_rule_states (rule_id, firing, updated_at, detail)"
                        + " VALUES (:rule_id, :firing, :now, :next) ON CONFLICT(rule_id) DO NOTHING")
                .param("rule_id", ruleId).param("firing", false).param("now", now).param("next", next).update() > 0;
    }

    public void delete(int ruleId) {
        jdbc.sql("DELETE FROM notification_rule_states WHERE rule_id = :rule_id").param("rule_id", ruleId).update();
    }
}
