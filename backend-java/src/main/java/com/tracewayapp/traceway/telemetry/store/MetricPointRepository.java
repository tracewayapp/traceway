package com.tracewayapp.traceway.telemetry.store;

import com.tracewayapp.traceway.db.Repositories;
import com.tracewayapp.traceway.telemetry.model.MetricPoint;

import java.util.List;

/** metric_points. */
public interface MetricPointRepository {
    static MetricPointRepository get() {
        return Repositories.get(MetricPointRepository.class);
    }

    void insert(List<MetricPoint> points);
}
