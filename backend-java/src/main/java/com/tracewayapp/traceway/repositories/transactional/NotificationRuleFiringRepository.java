package com.tracewayapp.traceway.repositories.transactional;

import com.tracewayapp.traceway.models.notifications.NotificationRuleFiring;
import com.tracewayapp.traceway.models.oncall.Page;
import java.time.Instant;
import java.util.List;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.core.simple.JdbcClient.StatementSpec;
import org.springframework.stereotype.Repository;


/** The series a grouped metric rule has an open alert for. */
@Repository
public class NotificationRuleFiringRepository {
    private static final String ROW = " WHERE rule_id = :rule_id AND page_key = :key AND token = :token";

    private final JdbcClient jdbc;

    NotificationRuleFiringRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    private StatementSpec on(String sql, int ruleId, String token) {
        return jdbc.sql(sql).param("rule_id", ruleId).param("token", token).param("key", Page.dedupKey(ruleId, token));
    }

    public List<NotificationRuleFiring> findByRule(int ruleId) {
        return jdbc.sql("SELECT id, rule_id, token, since, silent_since, last_notified_at FROM notification_rule_firing"
                + " WHERE rule_id = :rule_id ORDER BY token").param("rule_id", ruleId).query(NotificationRuleFiring.class).list();
    }

    /** True when this call opened the alert, so of two instances only one sends it. Opening starts its cooldown. */
    public boolean insert(int ruleId, String token, Instant now) {
        return on("INSERT INTO notification_rule_firing (rule_id, token, page_key, since, last_notified_at)"
                + " VALUES (:rule_id, :token, :key, :since, :since) ON CONFLICT(rule_id, page_key) DO NOTHING", ruleId, token)
                .param("since", now).update() > 0;
    }

    /** True when this call closed the alert, so only one instance sends the notice that closes it. */
    public boolean delete(int ruleId, String token) {
        return on("DELETE FROM notification_rule_firing" + ROW, ruleId, token).update() > 0;
    }

    public void setSilentSince(int ruleId, String token, Instant silentSince) {
        on("UPDATE notification_rule_firing SET silent_since = :at" + ROW, ruleId, token).param("at", silentSince).update();
    }

    /** Restarts the cooldown of an open alert that was sent again. */
    public void markNotified(int ruleId, String token, Instant now) {
        on("UPDATE notification_rule_firing SET last_notified_at = :at" + ROW, ruleId, token).param("at", now).update();
    }

    public void deleteByRule(int ruleId) {
        jdbc.sql("DELETE FROM notification_rule_firing WHERE rule_id = :rule_id").param("rule_id", ruleId).update();
    }
}
