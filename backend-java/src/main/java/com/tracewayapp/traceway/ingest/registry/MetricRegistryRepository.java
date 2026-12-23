package com.tracewayapp.traceway.ingest.registry;

import com.tracewayapp.traceway.db.Repositories;
import org.jdbi.v3.core.Handle;

import java.util.List;
import java.util.UUID;

/** metric_registry: the type, unit and description of every metric name a project has sent. */
public interface MetricRegistryRepository {
    static MetricRegistryRepository get() {
        return Repositories.get(MetricRegistryRepository.class);
    }

    /** Null when the project never sent the metric. */
    RegisteredMetric findByProjectAndName(Handle tx, UUID projectId, String name);

    /** By name. */
    List<RegisteredMetric> findByProject(Handle tx, UUID projectId);

    /** {@code metric.id()} is ignored. */
    void insert(Handle tx, RegisteredMetric metric);

    void update(Handle tx, RegisteredMetric metric);
}
