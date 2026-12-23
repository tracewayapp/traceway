package com.tracewayapp.traceway.telemetry.store;

import com.tracewayapp.traceway.telemetry.model.MetricPoint;

import java.util.List;

public final class SqliteMetricPointRepository implements MetricPointRepository {
    @Override
    public void insert(List<MetricPoint> points) {
        SqliteInserts.insert("metric_points", "project_id, name, value, tags, recorded_at", points, p -> new Object[] {
            p.projectId(), p.name(), p.value(), SqliteInserts.json(p.tags()), p.recordedAt()});
    }
}
