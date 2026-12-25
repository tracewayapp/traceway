package com.tracewayapp.traceway.repositories.telemetry.clickhouse;

import com.tracewayapp.traceway.config.ClickHouseStorage;
import com.tracewayapp.traceway.db.clickhouse.InsertStatement;
import com.tracewayapp.traceway.db.clickhouse.Partition;
import com.tracewayapp.traceway.models.telemetry.MetricPoint;
import com.tracewayapp.traceway.repositories.telemetry.MetricPointRepository;
import java.util.List;
import org.springframework.stereotype.Repository;

@Repository
@ClickHouseStorage
public class ClickHouseMetricPointRepository implements MetricPointRepository {
    private static final InsertStatement INSERT =
            InsertStatement.of("metric_points", "project_id, name, value, tags, recorded_at", Partition.daily("recorded_at"));

    private final ClickHouseInserts clickHouseInserts;

    ClickHouseMetricPointRepository(ClickHouseInserts clickHouseInserts) {
        this.clickHouseInserts = clickHouseInserts;
    }

    @Override
    public void insert(List<MetricPoint> points) {
        clickHouseInserts.insert(INSERT, points,
                p -> new Object[] {p.projectId(), p.name(), p.value(), p.tags(), p.recordedAt()});
    }
}
