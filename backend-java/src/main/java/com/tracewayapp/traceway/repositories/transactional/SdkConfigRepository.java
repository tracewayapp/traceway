package com.tracewayapp.traceway.repositories.transactional;

import com.tracewayapp.traceway.db.Db;
import com.tracewayapp.traceway.db.Dialect;
import com.tracewayapp.traceway.db.PgNotify;
import com.tracewayapp.traceway.models.sdkconfig.CaptureStage;
import com.tracewayapp.traceway.models.sdkconfig.SdkCapture;
import com.tracewayapp.traceway.models.sdkconfig.SdkConfigRule;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.core.simple.JdbcClient.StatementSpec;
import org.springframework.stereotype.Repository;

/** The main database, SQLite or PostgreSQL. */
@Repository
public class SdkConfigRepository {
    private static final String RULE_COLUMNS =
            "id, project_id, name, position, enabled, conditions, settings, created_by, created_at, updated_at";
    private static final String CAPTURE_COLUMNS = "id, project_id, label, conditions, actions, expires_at, cancelled_at, "
            + "created_by, created_at, delivered_at, applied_at, received_at";

    private final JdbcClient jdbc;
    private final Db db;
    private final PgNotify pgNotify;

    SdkConfigRepository(JdbcClient jdbc, Db db, PgNotify pgNotify) {
        this.jdbc = jdbc;
        this.db = db;
        this.pgNotify = pgNotify;
    }

    /** Holds other writers of the project's configuration off until the transaction ends. */
    public void lockProject(UUID projectId) {
        if (db.mainDialect() == Dialect.POSTGRES) {
            jdbc.sql("SELECT id FROM projects WHERE id = :id FOR UPDATE").param("id", projectId).query(UUID.class).single();
        }
    }

    public List<SdkConfigRule> listRules(UUID projectId) {
        return jdbc.sql("SELECT " + RULE_COLUMNS + " FROM sdk_config_rules WHERE project_id = :project_id "
                        + "ORDER BY position ASC, id ASC")
                .param("project_id", projectId)
                .query(SdkConfigRule.class)
                .list();
    }

    public Optional<SdkConfigRule> findRule(UUID projectId, long id) {
        return jdbc.sql("SELECT " + RULE_COLUMNS + " FROM sdk_config_rules WHERE id = :id AND project_id = :project_id")
                .param("id", id)
                .param("project_id", projectId)
                .query(SdkConfigRule.class)
                .optional();
    }

    /** Stores a rule, whose id is ignored, and returns it with the id it got. */
    public SdkConfigRule createRule(SdkConfigRule rule) {
        long id = bind(jdbc.sql("INSERT INTO sdk_config_rules (project_id, name, position, enabled, conditions, settings, "
                        + "created_by, created_at, updated_at) VALUES (:project_id, :name, :position, :enabled, :conditions, "
                        + ":settings, :created_by, :created_at, :updated_at) RETURNING id"), rule)
                .param("project_id", rule.projectId())
                .param("created_by", rule.createdBy())
                .param("created_at", rule.createdAt())
                .query(Long.class)
                .single();
        pgNotify.sdkConfigChanged(rule.projectId());
        return new SdkConfigRule(id, rule.projectId(), rule.name(), rule.position(), rule.enabled(), rule.conditions(),
                rule.settings(), rule.createdBy(), rule.createdAt(), rule.updatedAt());
    }

    public void updateRule(SdkConfigRule rule) {
        bind(jdbc.sql("UPDATE sdk_config_rules SET name = :name, position = :position, enabled = :enabled, "
                        + "conditions = :conditions, settings = :settings, updated_at = :updated_at "
                        + "WHERE id = :id AND project_id = :project_id"), rule)
                .param("id", rule.id())
                .param("project_id", rule.projectId())
                .update();
        pgNotify.sdkConfigChanged(rule.projectId());
    }

    private static StatementSpec bind(StatementSpec statement, SdkConfigRule rule) {
        return statement.param("name", rule.name())
                .param("position", rule.position())
                .param("enabled", rule.enabled())
                .param("conditions", rule.conditions())
                .param("settings", rule.settings())
                .param("updated_at", rule.updatedAt());
    }

    public void deleteRule(UUID projectId, long id) {
        jdbc.sql("DELETE FROM sdk_config_rules WHERE id = :id AND project_id = :project_id")
                .param("id", id)
                .param("project_id", projectId)
                .update();
        pgNotify.sdkConfigChanged(projectId);
    }

    /** Gives the rules the order of the list. */
    public void setPositions(UUID projectId, List<Long> ids) {
        for (int position = 0; position < ids.size(); position++) {
            jdbc.sql("UPDATE sdk_config_rules SET position = :position WHERE id = :id AND project_id = :project_id")
                    .param("position", position)
                    .param("id", ids.get(position))
                    .param("project_id", projectId)
                    .update();
        }
        pgNotify.sdkConfigChanged(projectId);
    }

    /** Active captures first, then the most recent of the others. */
    public List<SdkCapture> listCaptures(UUID projectId, int limit) {
        return jdbc.sql("SELECT " + CAPTURE_COLUMNS + " FROM sdk_captures WHERE project_id = :project_id ORDER BY "
                        + "CASE WHEN cancelled_at IS NULL AND expires_at > :now THEN 0 ELSE 1 END, created_at DESC LIMIT :limit")
                .param("project_id", projectId)
                .param("now", Instant.now())
                .param("limit", limit)
                .query(SdkCapture.class)
                .list();
    }

    public List<SdkCapture> listActiveCaptures(UUID projectId, Instant now) {
        return jdbc.sql("SELECT " + CAPTURE_COLUMNS + " FROM sdk_captures WHERE project_id = :project_id "
                        + "AND cancelled_at IS NULL AND expires_at > :now ORDER BY created_at DESC")
                .param("project_id", projectId)
                .param("now", now)
                .query(SdkCapture.class)
                .list();
    }

    public void createCapture(SdkCapture capture) {
        jdbc.sql("INSERT INTO sdk_captures (id, project_id, label, conditions, actions, expires_at, created_by, "
                        + "created_at) VALUES (:id, :project_id, :label, :conditions, :actions, :expires_at, :created_by, :created_at)")
                .param("id", capture.id())
                .param("project_id", capture.projectId())
                .param("label", capture.label())
                .param("conditions", capture.conditions())
                .param("actions", capture.actions())
                .param("expires_at", capture.expiresAt())
                .param("created_by", capture.createdBy())
                .param("created_at", capture.createdAt())
                .update();
        pgNotify.sdkConfigChanged(capture.projectId());
    }

    public void cancelCapture(UUID projectId, UUID id, Instant at) {
        jdbc.sql("UPDATE sdk_captures SET cancelled_at = :at WHERE id = :id AND project_id = :project_id "
                        + "AND cancelled_at IS NULL")
                .param("at", at)
                .param("id", id)
                .param("project_id", projectId)
                .update();
        pgNotify.sdkConfigChanged(projectId);
    }

    /** Notes the first time a client reached the stage; it never extends or revives a capture. */
    public void markCaptureProgress(UUID projectId, UUID id, CaptureStage stage, Instant at) {
        String column = switch (stage) {
            case DELIVERED -> "delivered_at";
            case APPLIED -> "applied_at";
            case RECEIVED -> "received_at";
        };
        // Data a client buffered may arrive after the capture ended.
        String whileActive = stage == CaptureStage.RECEIVED ? "" : " AND cancelled_at IS NULL AND expires_at > :at";
        jdbc.sql("UPDATE sdk_captures SET " + column + " = :at WHERE id = :id AND project_id = :project_id AND "
                        + column + " IS NULL" + whileActive)
                .param("at", at)
                .param("id", id)
                .param("project_id", projectId)
                .update();
    }
}
