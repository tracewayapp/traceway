package com.tracewayapp.traceway.repositories.telemetry;

import com.tracewayapp.traceway.models.telemetry.MetricPoint;
import java.util.List;
import java.util.UUID;
import org.jspecify.annotations.Nullable;

/** metric_points. */
public interface MetricPointRepository {
    void insert(List<MetricPoint> points);

    /** Rows to fill for the project; null when the store takes them only as {@link MetricPoint}s. */
    default @Nullable MetricPointRows newRows(UUID projectId) {
        return null;
    }
}
