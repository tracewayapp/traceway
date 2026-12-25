package com.tracewayapp.traceway.repositories.telemetry.embedded;

import com.tracewayapp.traceway.config.EmbeddedStorage;
import com.tracewayapp.traceway.config.Storage;
import com.tracewayapp.traceway.db.Db;
import com.tracewayapp.traceway.models.telemetry.MetricPoint;
import com.tracewayapp.traceway.repositories.telemetry.AttributeText;
import com.tracewayapp.traceway.repositories.telemetry.MetricPointRepository;
import java.util.List;
import org.springframework.stereotype.Repository;

@Repository
@EmbeddedStorage
class EmbeddedMetricPointRepository implements MetricPointRepository {
    private static final TableRows<MetricPoint> METRIC_POINTS = new TableRows<>("metric_points",
            "project_id, name, value, tags, recorded_at", p -> new Object[] {
                p.projectId(), p.name(), p.value(), AttributeText.json(p.tags()), p.recordedAt()});
    /** A column of its own is much cheaper to read in DuckDB than a tag. */
    private static final TableRows<MetricPoint> WITH_SERVER = METRIC_POINTS.with("server_name",
            point -> point.tags() == null ? "" : point.tags().getOrDefault("server_name", ""));

    private final RowWriter writer;
    private final TableRows<MetricPoint> table;

    EmbeddedMetricPointRepository(Db db, RowWriter writer) {
        this.writer = writer;
        this.table = db.storage() == Storage.DUCKDB ? WITH_SERVER : METRIC_POINTS;
    }

    @Override
    public void insert(List<MetricPoint> points) {
        writer.write(table, points);
    }
}
