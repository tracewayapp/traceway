package com.tracewayapp.traceway.telemetry.store;

import com.tracewayapp.traceway.db.clickhouse.InsertStatement;
import com.tracewayapp.traceway.db.clickhouse.Partition;
import com.tracewayapp.traceway.telemetry.model.MetricPoint;

import java.util.List;

public final class ClickHouseMetricPointRepository implements MetricPointRepository {
    private static final InsertStatement INSERT =
            InsertStatement.of("metric_points", "project_id, name, value, tags, recorded_at", Partition.daily("recorded_at"));

    @Override
    public void insert(List<MetricPoint> points) {
        ClickHouseInserts.insert(INSERT, points,
                p -> new Object[] {p.projectId(), p.name(), p.value(), p.tags(), p.recordedAt()});
    }
}
