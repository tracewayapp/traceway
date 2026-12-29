package com.tracewayapp.traceway.repositories.telemetry.clickhouse;

import com.tracewayapp.traceway.config.ClickHouseStorage;
import com.tracewayapp.traceway.db.clickhouse.InsertStatement;
import com.tracewayapp.traceway.db.clickhouse.Partition;
import com.tracewayapp.traceway.models.telemetry.MetricPoint;
import com.tracewayapp.traceway.repositories.telemetry.MetricPointRepository;
import com.tracewayapp.traceway.repositories.telemetry.MetricPointRows;
import java.util.List;
import java.util.UUID;
import org.jspecify.annotations.Nullable;
import org.springframework.stereotype.Repository;

@Repository
@ClickHouseStorage
public class ClickHouseMetricPointRepository implements MetricPointRepository {
    static final InsertStatement INSERT =
            InsertStatement.of("metric_points", "project_id, name, value, tags, recorded_at", Partition.daily("recorded_at"));

    private final ClickHouseInserts clickHouseInserts;
    private final BlockPool<NativeMetricPointRows.Columns> blocks;

    ClickHouseMetricPointRepository(ClickHouseInserts clickHouseInserts) {
        this.clickHouseInserts = clickHouseInserts;
        this.blocks = new BlockPool<>(INSERT, clickHouseInserts, NativeMetricPointRows.Columns::new);
    }

    @Override
    public @Nullable MetricPointRows newRows(UUID projectId) {
        NativeMetricPointRows.Columns columns = blocks.take();
        return columns == null ? null : new NativeMetricPointRows(blocks, columns, projectId);
    }

    @Override
    public void insert(List<MetricPoint> points) {
        clickHouseInserts.insert(INSERT, points, ClickHouseMetricPointRepository::values);
    }

    static Object[] values(MetricPoint p) {
        return new Object[] {p.projectId(), p.name(), p.value(), p.tags(), p.recordedAt()};
    }
}
