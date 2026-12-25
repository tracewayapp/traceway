package com.tracewayapp.traceway.repositories.transactional;

import com.tracewayapp.traceway.db.Db;
import com.tracewayapp.traceway.db.Rows;
import com.tracewayapp.traceway.models.notifications.NotificationRule;
import com.tracewayapp.traceway.models.notifications.NotificationRuleWithChannel;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/** The alert rules of a project. */
@Repository
public class NotificationRuleRepository {
    private static final String EVENT_TYPES = "('new_error', 'error_regression', 'ai_trace_cost', 'ai_conversation_cost',"
            + " 'ai_flagged_content', 'check_down')";
    private static final String WITH_CHANNEL = "SELECT r.id, r.project_id, r.channel_id, r.name, r.rule_type, r.config,"
            + " r.enabled, r.cooldown_minutes, r.severity, r.snoozed_until, r.created_by, r.created_at, r.updated_at,"
            + " c.name as channel_name, c.channel_type as channel_type FROM notification_rules r"
            + " JOIN notification_channels c ON c.id = r.channel_id ";
    private static final String SELECT = "SELECT id, project_id, channel_id, name, rule_type, config, enabled,"
            + " cooldown_minutes, severity, snoozed_until, created_by, created_at, updated_at FROM notification_rules"
            + " WHERE id = :id";

    private final JdbcClient jdbc;
    private final Db db;

    NotificationRuleRepository(JdbcClient jdbc, Db db) {
        this.jdbc = jdbc;
        this.db = db;
    }

    public List<NotificationRuleWithChannel> findByProjectWithChannel(UUID projectId) {
        return jdbc.sql(WITH_CHANNEL + "WHERE r.project_id = :project_id ORDER BY r.created_at DESC")
                .param("project_id", projectId).query(NotificationRuleWithChannel.class).list();
    }

    public Optional<NotificationRule> findById(int id) {
        return jdbc.sql(SELECT).param("id", id).query(NotificationRule.class).optional();
    }

    public Optional<NotificationRule> findByIdForUpdate(int id) {
        return jdbc.sql(SELECT + (db.isSqlite() ? "" : " FOR UPDATE")).param("id", id)
                .query(NotificationRule.class).optional();
    }

    public List<NotificationRuleWithChannel> findEnabledPolledRules() {
        return jdbc.sql(WITH_CHANNEL + "WHERE r.enabled = true AND c.enabled = true AND r.rule_type NOT IN " + EVENT_TYPES)
                .query(NotificationRuleWithChannel.class).list();
    }

    public List<NotificationRuleWithChannel> findEnabledEventRules(UUID projectId) {
        return jdbc.sql(WITH_CHANNEL + "WHERE r.project_id = :project_id AND r.enabled = true AND c.enabled = true"
                + " AND r.rule_type IN " + EVENT_TYPES)
                .param("project_id", projectId).query(NotificationRuleWithChannel.class).list();
    }

    public int create(NotificationRule rule) {
        return Rows.insert(jdbc, "notification_rules", rule);
    }

    public void update(NotificationRule rule) {
        Rows.update(jdbc, "notification_rules", rule);
    }

    public void delete(int id) {
        jdbc.sql("DELETE FROM notification_rules WHERE id = :id").param("id", id).update();
    }

    public void updateEnabled(int id, boolean enabled) {
        jdbc.sql("UPDATE notification_rules SET enabled = :enabled, updated_at = :now WHERE id = :id")
                .param("enabled", enabled).param("now", Instant.now()).param("id", id).update();
    }

    public void updateSnoozedUntil(int id, Instant snoozedUntil) {
        jdbc.sql("UPDATE notification_rules SET snoozed_until = :until, updated_at = :now WHERE id = :id")
                .param("until", snoozedUntil).param("now", Instant.now()).param("id", id).update();
    }
}
