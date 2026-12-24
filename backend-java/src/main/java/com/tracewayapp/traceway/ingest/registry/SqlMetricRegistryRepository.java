package com.tracewayapp.traceway.ingest.registry;

import com.tracewayapp.traceway.db.Rows;
import jakarta.inject.Inject;
import jakarta.inject.Singleton;
import org.jdbi.v3.core.Handle;

import java.util.List;
import java.util.UUID;

@Singleton
public final class SqlMetricRegistryRepository implements MetricRegistryRepository {
    private static final String TABLE = "metric_registry";
    private static final String SELECT =
            "SELECT id, project_id, name, metric_type, unit, description, created_at FROM metric_registry WHERE project_id = :project_id";

    @Inject
    SqlMetricRegistryRepository() {
}

    @Override
    public RegisteredMetric findByProjectAndName(Handle tx, UUID projectId, String name) {
        return tx.createQuery(SELECT + " AND name = :name")
                .bind("project_id", projectId)
                .bind("name", name)
                .mapTo(RegisteredMetric.class)
                .findFirst()
                .orElse(null);
    }

    @Override
    public List<RegisteredMetric> findByProject(Handle tx, UUID projectId) {
        return tx.createQuery(SELECT + " ORDER BY name ASC").bind("project_id", projectId).mapTo(RegisteredMetric.class).list();
    }

    @Override
    public void insert(Handle tx, RegisteredMetric metric) {
        Rows.insert(tx, TABLE, metric);
    }

    @Override
    public void update(Handle tx, RegisteredMetric metric) {
        Rows.update(tx, TABLE, metric);
    }
}
