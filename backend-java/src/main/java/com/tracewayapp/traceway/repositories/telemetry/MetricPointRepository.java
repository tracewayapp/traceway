package com.tracewayapp.traceway.repositories.telemetry;

import com.tracewayapp.traceway.models.telemetry.MetricPoint;
import java.util.List;

/** metric_points. */
public interface MetricPointRepository {
    void insert(List<MetricPoint> points);
}
