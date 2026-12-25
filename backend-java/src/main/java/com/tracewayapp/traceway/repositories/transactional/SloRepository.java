package com.tracewayapp.traceway.repositories.transactional;

import com.tracewayapp.traceway.models.slo.SliConfig;
import com.tracewayapp.traceway.models.slo.Slo;
import com.tracewayapp.traceway.models.slo.Snapshot;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.core.simple.JdbcClient.StatementSpec;
import org.springframework.stereotype.Repository;

@Repository
public class SloRepository {
    /**
     * How a metric read by a query is stored. A worker from before queries must fail on a kind it does not know instead of
     * scoring the query as a metric without a name, during a rolling upgrade or after a rollback.
     */
    private static final String QUERY_KIND = "metric_query";
    private static final String SELECT = "SELECT id, project_id, name, description, CASE WHEN sli_kind = '" + QUERY_KIND
            + "' THEN 'metric' ELSE sli_kind END AS sli_kind, sli_config, target_percent, window_days, bucket_minutes, enabled,"
            + " status, current_sli, budget_remaining, burn_rate_1h, burn_rate_6h, computed_at, history_from, last_bucket_at,"
            + " sli_since, gap_from, gap_to, revision, created_by, created_at, updated_at FROM slos ";

    private final JdbcClient jdbc;

    SloRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    private static String storedKind(Slo slo) {
        try {
            return SliConfig.parse(slo.sliKind(), slo.sliConfig()) instanceof SliConfig.Metric metric && metric.readsQuery()
                    ? QUERY_KIND : slo.sliKind();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static StatementSpec bindDefinition(StatementSpec statement, Slo slo) {
        return statement.param("name", slo.name()).param("description", slo.description()).param("sli_kind", storedKind(slo))
                .param("sli_config", slo.sliConfig()).param("target_percent", slo.targetPercent())
                .param("window_days", slo.windowDays()).param("bucket_minutes", slo.bucketMinutes()).param("enabled", slo.enabled())
                .param("updated_at", slo.updatedAt());
    }

    public int create(Slo slo) {
        return bindDefinition(jdbc.sql("""
                INSERT INTO slos (project_id, name, description, sli_kind, sli_config, target_percent, window_days, bucket_minutes,
                    enabled, status, sli_since, revision, created_by, created_at, updated_at)
                VALUES (:project_id, :name, :description, :sli_kind, :sli_config, :target_percent, :window_days, :bucket_minutes,
                    :enabled, :status, :sli_since, :revision, :created_by, :created_at, :updated_at)
                RETURNING id"""), slo)
                .param("project_id", slo.projectId()).param("status", slo.status()).param("sli_since", slo.sliSince())
                .param("revision", slo.revision()).param("created_by", slo.createdBy()).param("created_at", slo.createdAt()).query(Integer.class).single();
    }

    /** Writes the definition; the snapshot stays. */
    public void update(Slo slo) {
        bindDefinition(jdbc.sql("""
                UPDATE slos SET name = :name, description = :description, sli_kind = :sli_kind, sli_config = :sli_config,
                    target_percent = :target_percent, window_days = :window_days, bucket_minutes = :bucket_minutes,
                    enabled = :enabled, updated_at = :updated_at, revision = revision + 1
                WHERE id = :id"""), slo).param("id", slo.id()).update();
    }

    /** Forgets the snapshot and what was computed, for a definition that measures something else from now on. */
    public void resetHistory(int id, Instant now) {
        jdbc.sql("""
                UPDATE slos SET status = 'no_data', current_sli = NULL, budget_remaining = NULL, burn_rate_1h = NULL,
                    burn_rate_6h = NULL, computed_at = NULL, history_from = NULL, last_bucket_at = NULL, gap_from = NULL,
                    gap_to = NULL, sli_since = :now
                WHERE id = :id""").param("now", now).param("id", id).update();
    }

    /** False when the objective was edited or deleted since {@code revision}. */
    public boolean updateSnapshot(int id, int revision, Snapshot s) {
        return jdbc.sql("""
                UPDATE slos SET status = :status, current_sli = :current_sli, budget_remaining = :budget_remaining,
                    burn_rate_1h = :burn_rate_1h, burn_rate_6h = :burn_rate_6h, computed_at = :computed_at,
                    history_from = :history_from, last_bucket_at = :last_bucket_at, gap_from = :gap_from, gap_to = :gap_to
                WHERE id = :id AND revision = :revision""")
                .param("status", s.status()).param("current_sli", s.currentSli()).param("budget_remaining", s.budgetRemaining())
                .param("burn_rate_1h", s.burnRate1h()).param("burn_rate_6h", s.burnRate6h()).param("computed_at", s.computedAt())
                .param("history_from", s.historyFrom()).param("last_bucket_at", s.lastBucketAt()).param("gap_from", s.gapFrom())
                .param("gap_to", s.gapTo()).param("id", id).param("revision", revision).update() > 0;
    }

    public void delete(int id, UUID projectId) {
        jdbc.sql("DELETE FROM slos WHERE id = :id AND project_id = :project_id").param("id", id)
                .param("project_id", projectId).update();
    }

    public Optional<Slo> findById(int id) {
        return jdbc.sql(SELECT + "WHERE id = :id").param("id", id).query(Slo.class).optional();
    }

    public Optional<Slo> findByIdForProject(int id, UUID projectId) {
        return jdbc.sql(SELECT + "WHERE id = :id AND project_id = :project_id").param("id", id)
                .param("project_id", projectId).query(Slo.class).optional();
    }

    /** By name. */
    public List<Slo> findByProject(UUID projectId) {
        return jdbc.sql(SELECT + "WHERE project_id = :project_id ORDER BY name ASC, id ASC").param("project_id", projectId)
                .query(Slo.class).list();
    }

    public List<Slo> findEnabled() {
        return jdbc.sql(SELECT + "WHERE enabled = true ORDER BY id ASC").query(Slo.class).list();
    }

    public int countBreachedByProject(UUID projectId) {
        return jdbc.sql("SELECT COUNT(*) FROM slos WHERE project_id = :project_id AND enabled = true AND status = 'breached'")
                .param("project_id", projectId).query(Integer.class).single();
    }
}
