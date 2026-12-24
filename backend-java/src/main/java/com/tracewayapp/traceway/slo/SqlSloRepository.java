package com.tracewayapp.traceway.slo;

import com.tracewayapp.traceway.json.RawJson;
import jakarta.inject.Inject;
import jakarta.inject.Singleton;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.jdbi.v3.core.Handle;
import org.jdbi.v3.core.statement.SqlStatement;

@Singleton
final class SqlSloRepository implements SloRepository {
    /**
     * How a metric read by a query is stored. A worker from before queries must fail on a kind it does not know instead of
     * scoring the query as a metric without a name, during a rolling upgrade or after a rollback.
     */
    private static final String QUERY_KIND = "metric_query";
    private static final String SELECT = "SELECT id, project_id, name, description, CASE WHEN sli_kind = '" + QUERY_KIND
            + "' THEN 'metric' ELSE sli_kind END AS sli_kind, sli_config, target_percent, window_days, bucket_minutes, enabled,"
            + " status, current_sli, budget_remaining, burn_rate_1h, burn_rate_6h, computed_at, history_from, last_bucket_at,"
            + " sli_since, gap_from, gap_to, revision, created_by, created_at, updated_at FROM slos ";

    @Inject
    SqlSloRepository() {
}

    private static String storedKind(Slo slo) {
        try {
            return SliConfig.parse(slo.sliKind(), slo.sliConfig()) instanceof SliConfig.Metric metric && metric.readsQuery()
                    ? QUERY_KIND : slo.sliKind();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static <S extends SqlStatement<S>> S bindDefinition(S statement, Slo slo) {
        return statement.bind("name", slo.name()).bind("description", slo.description()).bind("sli_kind", storedKind(slo))
                .bindByType("sli_config", slo.sliConfig(), RawJson.class).bind("target_percent", slo.targetPercent())
                .bind("window_days", slo.windowDays()).bind("bucket_minutes", slo.bucketMinutes()).bind("enabled", slo.enabled())
                .bind("updated_at", slo.updatedAt());
    }

    @Override
    public int create(Handle tx, Slo slo) {
        return bindDefinition(tx.createUpdate("""
                INSERT INTO slos (project_id, name, description, sli_kind, sli_config, target_percent, window_days, bucket_minutes,
                    enabled, status, sli_since, revision, created_by, created_at, updated_at)
                VALUES (:project_id, :name, :description, :sli_kind, :sli_config, :target_percent, :window_days, :bucket_minutes,
                    :enabled, :status, :sli_since, :revision, :created_by, :created_at, :updated_at)"""), slo)
                .bind("project_id", slo.projectId()).bind("status", slo.status()).bind("sli_since", slo.sliSince())
                .bind("revision", slo.revision()).bind("created_by", slo.createdBy()).bind("created_at", slo.createdAt())
                .executeAndReturnGeneratedKeys("id").mapTo(Integer.class).one();
    }

    @Override
    public void update(Handle tx, Slo slo) {
        bindDefinition(tx.createUpdate("""
                UPDATE slos SET name = :name, description = :description, sli_kind = :sli_kind, sli_config = :sli_config,
                    target_percent = :target_percent, window_days = :window_days, bucket_minutes = :bucket_minutes,
                    enabled = :enabled, updated_at = :updated_at, revision = revision + 1
                WHERE id = :id"""), slo).bind("id", slo.id()).execute();
    }

    @Override
    public void resetHistory(Handle tx, int id, Instant now) {
        tx.createUpdate("""
                UPDATE slos SET status = 'no_data', current_sli = NULL, budget_remaining = NULL, burn_rate_1h = NULL,
                    burn_rate_6h = NULL, computed_at = NULL, history_from = NULL, last_bucket_at = NULL, gap_from = NULL,
                    gap_to = NULL, sli_since = :now
                WHERE id = :id""").bind("now", now).bind("id", id).execute();
    }

    @Override
    public boolean updateSnapshot(Handle tx, int id, int revision, Snapshot s) {
        return tx.createUpdate("""
                UPDATE slos SET status = :status, current_sli = :current_sli, budget_remaining = :budget_remaining,
                    burn_rate_1h = :burn_rate_1h, burn_rate_6h = :burn_rate_6h, computed_at = :computed_at,
                    history_from = :history_from, last_bucket_at = :last_bucket_at, gap_from = :gap_from, gap_to = :gap_to
                WHERE id = :id AND revision = :revision""")
                .bind("status", s.status()).bind("current_sli", s.currentSli()).bind("budget_remaining", s.budgetRemaining())
                .bind("burn_rate_1h", s.burnRate1h()).bind("burn_rate_6h", s.burnRate6h()).bind("computed_at", s.computedAt())
                .bind("history_from", s.historyFrom()).bind("last_bucket_at", s.lastBucketAt()).bind("gap_from", s.gapFrom())
                .bind("gap_to", s.gapTo()).bind("id", id).bind("revision", revision).execute() > 0;
    }

    @Override
    public void delete(Handle tx, int id, UUID projectId) {
        tx.createUpdate("DELETE FROM slos WHERE id = :id AND project_id = :project_id").bind("id", id)
                .bind("project_id", projectId).execute();
    }

    @Override
    public Optional<Slo> findById(Handle tx, int id) {
        return tx.createQuery(SELECT + "WHERE id = :id").bind("id", id).mapTo(Slo.class).findFirst();
    }

    @Override
    public Optional<Slo> findByIdForProject(Handle tx, int id, UUID projectId) {
        return tx.createQuery(SELECT + "WHERE id = :id AND project_id = :project_id").bind("id", id)
                .bind("project_id", projectId).mapTo(Slo.class).findFirst();
    }

    @Override
    public List<Slo> findByProject(Handle tx, UUID projectId) {
        return tx.createQuery(SELECT + "WHERE project_id = :project_id ORDER BY name ASC, id ASC").bind("project_id", projectId)
                .mapTo(Slo.class).list();
    }

    @Override
    public List<Slo> findEnabled(Handle tx) {
        return tx.createQuery(SELECT + "WHERE enabled = true ORDER BY id ASC").mapTo(Slo.class).list();
    }

    @Override
    public int countBreachedByProject(Handle tx, UUID projectId) {
        return tx.createQuery("SELECT COUNT(*) FROM slos WHERE project_id = :project_id AND enabled = true AND status = 'breached'")
                .bind("project_id", projectId).mapTo(Integer.class).one();
    }
}
