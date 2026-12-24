package com.tracewayapp.traceway.sdkconfig;

import com.tracewayapp.traceway.db.Db;
import com.tracewayapp.traceway.db.Dialect;
import com.tracewayapp.traceway.db.PgNotify;
import com.tracewayapp.traceway.json.RawJson;
import com.tracewayapp.traceway.sdkconfig.CaptureProgressRecorder.Stage;
import jakarta.inject.Inject;
import jakarta.inject.Singleton;
import org.jdbi.v3.core.Handle;
import org.jdbi.v3.core.statement.Update;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/** The main database, SQLite or PostgreSQL. */
@Singleton
final class SqlSdkConfigRepository implements SdkConfigRepository {
    private static final String RULE_COLUMNS =
            "id, project_id, name, position, enabled, conditions, settings, created_by, created_at, updated_at";
    private static final String CAPTURE_COLUMNS = "id, project_id, label, conditions, actions, expires_at, cancelled_at, "
            + "created_by, created_at, delivered_at, applied_at, received_at";

    private final Db db;
    private final PgNotify pgNotify;

    @Inject
    SqlSdkConfigRepository(Db db, PgNotify pgNotify) {
        this.db = db;
        this.pgNotify = pgNotify;
    }

    @Override
    public void lockProject(Handle tx, UUID projectId) {
        if (db.mainDialect() == Dialect.POSTGRES) {
            tx.createQuery("SELECT id FROM projects WHERE id = :id FOR UPDATE").bind("id", projectId).mapTo(UUID.class).one();
        }
    }

    @Override
    public List<SdkConfigRule> listRules(Handle tx, UUID projectId) {
        return tx.createQuery("SELECT " + RULE_COLUMNS + " FROM sdk_config_rules WHERE project_id = :project_id "
                        + "ORDER BY position ASC, id ASC")
                .bind("project_id", projectId)
                .mapTo(SdkConfigRule.class)
                .list();
    }

    @Override
    public Optional<SdkConfigRule> findRule(Handle tx, UUID projectId, long id) {
        return tx.createQuery("SELECT " + RULE_COLUMNS + " FROM sdk_config_rules WHERE id = :id AND project_id = :project_id")
                .bind("id", id)
                .bind("project_id", projectId)
                .mapTo(SdkConfigRule.class)
                .findFirst();
    }

    @Override
    public SdkConfigRule createRule(Handle tx, SdkConfigRule rule) {
        long id = bind(tx.createUpdate("INSERT INTO sdk_config_rules (project_id, name, position, enabled, conditions, settings, "
                        + "created_by, created_at, updated_at) VALUES (:project_id, :name, :position, :enabled, :conditions, "
                        + ":settings, :created_by, :created_at, :updated_at)"), rule)
                .bind("project_id", rule.projectId())
                .bind("created_by", rule.createdBy())
                .bind("created_at", rule.createdAt())
                .executeAndReturnGeneratedKeys("id")
                .mapTo(Long.class)
                .one();
        pgNotify.sdkConfigChanged(tx, rule.projectId());
        return new SdkConfigRule(id, rule.projectId(), rule.name(), rule.position(), rule.enabled(), rule.conditions(),
                rule.settings(), rule.createdBy(), rule.createdAt(), rule.updatedAt());
    }

    @Override
    public void updateRule(Handle tx, SdkConfigRule rule) {
        bind(tx.createUpdate("UPDATE sdk_config_rules SET name = :name, position = :position, enabled = :enabled, "
                        + "conditions = :conditions, settings = :settings, updated_at = :updated_at "
                        + "WHERE id = :id AND project_id = :project_id"), rule)
                .bind("id", rule.id())
                .bind("project_id", rule.projectId())
                .execute();
        pgNotify.sdkConfigChanged(tx, rule.projectId());
    }

    private static Update bind(Update statement, SdkConfigRule rule) {
        return statement.bind("name", rule.name())
                .bind("position", rule.position())
                .bind("enabled", rule.enabled())
                .bindByType("conditions", rule.conditions(), RawJson.class)
                .bindByType("settings", rule.settings(), RawJson.class)
                .bind("updated_at", rule.updatedAt());
    }

    @Override
    public void deleteRule(Handle tx, UUID projectId, long id) {
        tx.createUpdate("DELETE FROM sdk_config_rules WHERE id = :id AND project_id = :project_id")
                .bind("id", id)
                .bind("project_id", projectId)
                .execute();
        pgNotify.sdkConfigChanged(tx, projectId);
    }

    @Override
    public void setPositions(Handle tx, UUID projectId, List<Long> ids) {
        for (int position = 0; position < ids.size(); position++) {
            tx.createUpdate("UPDATE sdk_config_rules SET position = :position WHERE id = :id AND project_id = :project_id")
                    .bind("position", position)
                    .bind("id", ids.get(position))
                    .bind("project_id", projectId)
                    .execute();
        }
        pgNotify.sdkConfigChanged(tx, projectId);
    }

    @Override
    public List<SdkCapture> listCaptures(Handle tx, UUID projectId, int limit) {
        return tx.createQuery("SELECT " + CAPTURE_COLUMNS + " FROM sdk_captures WHERE project_id = :project_id ORDER BY "
                        + "CASE WHEN cancelled_at IS NULL AND expires_at > :now THEN 0 ELSE 1 END, created_at DESC LIMIT :limit")
                .bind("project_id", projectId)
                .bind("now", Instant.now())
                .bind("limit", limit)
                .mapTo(SdkCapture.class)
                .list();
    }

    @Override
    public List<SdkCapture> listActiveCaptures(Handle tx, UUID projectId, Instant now) {
        return tx.createQuery("SELECT " + CAPTURE_COLUMNS + " FROM sdk_captures WHERE project_id = :project_id "
                        + "AND cancelled_at IS NULL AND expires_at > :now ORDER BY created_at DESC")
                .bind("project_id", projectId)
                .bind("now", now)
                .mapTo(SdkCapture.class)
                .list();
    }

    @Override
    public void createCapture(Handle tx, SdkCapture capture) {
        tx.createUpdate("INSERT INTO sdk_captures (id, project_id, label, conditions, actions, expires_at, created_by, "
                        + "created_at) VALUES (:id, :project_id, :label, :conditions, :actions, :expires_at, :created_by, :created_at)")
                .bind("id", capture.id())
                .bind("project_id", capture.projectId())
                .bind("label", capture.label())
                .bindByType("conditions", capture.conditions(), RawJson.class)
                .bindByType("actions", capture.actions(), RawJson.class)
                .bind("expires_at", capture.expiresAt())
                .bind("created_by", capture.createdBy())
                .bind("created_at", capture.createdAt())
                .execute();
        pgNotify.sdkConfigChanged(tx, capture.projectId());
    }

    @Override
    public void cancelCapture(Handle tx, UUID projectId, UUID id, Instant at) {
        tx.createUpdate("UPDATE sdk_captures SET cancelled_at = :at WHERE id = :id AND project_id = :project_id "
                        + "AND cancelled_at IS NULL")
                .bind("at", at)
                .bind("id", id)
                .bind("project_id", projectId)
                .execute();
        pgNotify.sdkConfigChanged(tx, projectId);
    }

    @Override
    public void markCaptureProgress(Handle tx, UUID projectId, UUID id, Stage stage, Instant at) {
        String column = switch (stage) {
            case DELIVERED -> "delivered_at";
            case APPLIED -> "applied_at";
            case RECEIVED -> "received_at";
        };
        // Data a client buffered may arrive after the capture ended.
        String whileActive = stage == Stage.RECEIVED ? "" : " AND cancelled_at IS NULL AND expires_at > :at";
        tx.createUpdate("UPDATE sdk_captures SET " + column + " = :at WHERE id = :id AND project_id = :project_id AND "
                        + column + " IS NULL" + whileActive)
                .bind("at", at)
                .bind("id", id)
                .bind("project_id", projectId)
                .execute();
    }
}
