package com.tracewayapp.traceway.alerting;

import static com.tracewayapp.traceway.oncall.OncallModels.rulePageDedupKey;

import com.tracewayapp.traceway.alerting.AlertModels.NotificationRuleFiring;
import jakarta.inject.Inject;
import jakarta.inject.Singleton;
import java.time.Instant;
import java.util.List;
import org.jdbi.v3.core.Handle;
import org.jdbi.v3.core.statement.Update;

/** SQLite and PostgreSQL. */
@Singleton
final class SqlNotificationRuleFiringRepository implements NotificationRuleFiringRepository {
    private static final String ROW = " WHERE rule_id = :rule_id AND page_key = :key AND token = :token";

    @Inject
    SqlNotificationRuleFiringRepository() {
}

    private static Update on(Handle tx, String sql, int ruleId, String token) {
        return tx.createUpdate(sql).bind("rule_id", ruleId).bind("token", token).bind("key", rulePageDedupKey(ruleId, token));
    }

    @Override
    public List<NotificationRuleFiring> findByRule(Handle tx, int ruleId) {
        return tx.createQuery("SELECT id, rule_id, token, since, silent_since, last_notified_at FROM notification_rule_firing"
                + " WHERE rule_id = :rule_id ORDER BY token").bind("rule_id", ruleId).mapTo(NotificationRuleFiring.class).list();
    }

    /** True when this call opened the alert, so of two instances only one sends it. Opening starts its cooldown. */
    @Override
    public boolean insert(Handle tx, int ruleId, String token, Instant now) {
        return on(tx, "INSERT INTO notification_rule_firing (rule_id, token, page_key, since, last_notified_at)"
                + " VALUES (:rule_id, :token, :key, :since, :since) ON CONFLICT(rule_id, page_key) DO NOTHING", ruleId, token)
                .bind("since", now).execute() > 0;
    }

    /** True when this call closed the alert, so only one instance sends the notice that closes it. */
    @Override
    public boolean delete(Handle tx, int ruleId, String token) {
        return on(tx, "DELETE FROM notification_rule_firing" + ROW, ruleId, token).execute() > 0;
    }

    @Override
    public void setSilentSince(Handle tx, int ruleId, String token, Instant silentSince) {
        on(tx, "UPDATE notification_rule_firing SET silent_since = :at" + ROW, ruleId, token).bind("at", silentSince).execute();
    }

    /** Restarts the cooldown of an open alert that was sent again. */
    @Override
    public void markNotified(Handle tx, int ruleId, String token, Instant now) {
        on(tx, "UPDATE notification_rule_firing SET last_notified_at = :at" + ROW, ruleId, token).bind("at", now).execute();
    }

    @Override
    public void deleteByRule(Handle tx, int ruleId) {
        tx.createUpdate("DELETE FROM notification_rule_firing WHERE rule_id = :rule_id").bind("rule_id", ruleId).execute();
    }
}
