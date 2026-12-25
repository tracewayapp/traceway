package com.tracewayapp.traceway.repositories.transactional;

import com.tracewayapp.traceway.db.Rows;
import com.tracewayapp.traceway.models.metrics.RegisteredMetric;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/** The type, unit and description of every metric a project has sent. */
@Repository
public class MetricRegistryRepository {
    private static final String TABLE = "metric_registry";
    private static final String SELECT =
            "SELECT id, project_id, name, metric_type, unit, description, created_at FROM metric_registry"
            + " WHERE project_id = :project_id";

    private final JdbcClient jdbc;

    MetricRegistryRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    /** Empty when the project never sent the metric. */
    public Optional<RegisteredMetric> findByProjectAndName(UUID projectId, String name) {
        return jdbc.sql(SELECT + " AND name = :name").param("project_id", projectId).param("name", name)
                .query(RegisteredMetric.class).optional();
    }

    /** By name. */
    public List<RegisteredMetric> findByProject(UUID projectId) {
        return jdbc.sql(SELECT + " ORDER BY name ASC").param("project_id", projectId).query(RegisteredMetric.class).list();
    }

    /** {@code metric.id()} is ignored. */
    public void insert(RegisteredMetric metric) {
        Rows.insert(jdbc, TABLE, metric);
    }

    public void update(RegisteredMetric metric) {
        Rows.update(jdbc, TABLE, metric);
    }
}
