package com.tracewayapp.traceway.alerting;

import com.tracewayapp.traceway.alerting.AlertModels.NotificationRule;
import com.tracewayapp.traceway.alerting.AlertModels.NotificationRuleWithChannel;
import com.tracewayapp.traceway.db.Db;
import com.tracewayapp.traceway.db.Rows;
import jakarta.inject.Inject;
import jakarta.inject.Singleton;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.jdbi.v3.core.Handle;

/** SQLite and PostgreSQL. */
@Singleton
final class SqlNotificationRuleRepository implements NotificationRuleRepository {
    private static final String EVENT_TYPES = "('new_error', 'error_regression', 'ai_trace_cost', 'ai_conversation_cost',"
            + " 'ai_flagged_content', 'check_down')";
    private static final String WITH_CHANNEL = "SELECT r.id, r.project_id, r.channel_id, r.name, r.rule_type, r.config,"
            + " r.enabled, r.cooldown_minutes, r.severity, r.snoozed_until, r.created_by, r.created_at, r.updated_at,"
            + " c.name as channel_name, c.channel_type as channel_type FROM notification_rules r"
            + " JOIN notification_channels c ON c.id = r.channel_id ";
    private static final String SELECT = "SELECT id, project_id, channel_id, name, rule_type, config, enabled,"
            + " cooldown_minutes, severity, snoozed_until, created_by, created_at, updated_at FROM notification_rules"
            + " WHERE id = :id";

    private final Db db;

    @Inject
    SqlNotificationRuleRepository(Db db) {
        this.db = db;
    }

    @Override
    public List<NotificationRuleWithChannel> findByProjectWithChannel(Handle tx, UUID projectId) {
        return tx.createQuery(WITH_CHANNEL + "WHERE r.project_id = :project_id ORDER BY r.created_at DESC")
                .bind("project_id", projectId).mapTo(NotificationRuleWithChannel.class).list();
    }

    @Override
    public Optional<NotificationRule> findById(Handle tx, int id) {
        return tx.createQuery(SELECT).bind("id", id).mapTo(NotificationRule.class).findFirst();
    }

    @Override
    public Optional<NotificationRule> findByIdForUpdate(Handle tx, int id) {
        return tx.createQuery(SELECT + (db.isSqlite() ? "" : " FOR UPDATE")).bind("id", id)
                .mapTo(NotificationRule.class).findFirst();
    }

    @Override
    public List<NotificationRuleWithChannel> findEnabledPolledRules(Handle tx) {
        return tx.createQuery(WITH_CHANNEL + "WHERE r.enabled = true AND c.enabled = true AND r.rule_type NOT IN " + EVENT_TYPES)
                .mapTo(NotificationRuleWithChannel.class).list();
    }

    @Override
    public List<NotificationRuleWithChannel> findEnabledEventRules(Handle tx, UUID projectId) {
        return tx.createQuery(WITH_CHANNEL + "WHERE r.project_id = :project_id AND r.enabled = true AND c.enabled = true"
                + " AND r.rule_type IN " + EVENT_TYPES).bind("project_id", projectId).mapTo(NotificationRuleWithChannel.class).list();
    }

    @Override
    public int create(Handle tx, NotificationRule rule) {
        return Rows.insert(tx, "notification_rules", rule);
    }

    @Override
    public void update(Handle tx, NotificationRule rule) {
        Rows.update(tx, "notification_rules", rule);
    }

    @Override
    public void delete(Handle tx, int id) {
        tx.createUpdate("DELETE FROM notification_rules WHERE id = :id").bind("id", id).execute();
    }

    @Override
    public void updateEnabled(Handle tx, int id, boolean enabled) {
        tx.createUpdate("UPDATE notification_rules SET enabled = :enabled, updated_at = :now WHERE id = :id")
                .bind("enabled", enabled).bind("now", Instant.now()).bind("id", id).execute();
    }

    @Override
    public void updateSnoozedUntil(Handle tx, int id, Instant snoozedUntil) {
        tx.createUpdate("UPDATE notification_rules SET snoozed_until = :until, updated_at = :now WHERE id = :id")
                .bind("until", snoozedUntil).bind("now", Instant.now()).bind("id", id).execute();
    }
}
