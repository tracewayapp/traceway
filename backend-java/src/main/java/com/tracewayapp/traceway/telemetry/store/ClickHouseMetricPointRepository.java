package com.tracewayapp.traceway.telemetry.store;

import com.tracewayapp.traceway.db.clickhouse.InsertStatement;
import com.tracewayapp.traceway.db.clickhouse.Partition;
import com.tracewayapp.traceway.telemetry.model.MetricPoint;
import jakarta.inject.Inject;
import jakarta.inject.Singleton;

import java.util.List;

@Singleton
public final class ClickHouseMetricPointRepository implements MetricPointRepository {
    private static final InsertStatement INSERT =
            InsertStatement.of("metric_points", "project_id, name, value, tags, recorded_at", Partition.daily("recorded_at"));

    private final ClickHouseInserts clickHouseInserts;

    @Inject
    ClickHouseMetricPointRepository(ClickHouseInserts clickHouseInserts) {
        this.clickHouseInserts = clickHouseInserts;
    }

    @Override
    public void insert(List<MetricPoint> points) {
        clickHouseInserts.insert(INSERT, points,
                p -> new Object[] {p.projectId(), p.name(), p.value(), p.tags(), p.recordedAt()});
    }
}
