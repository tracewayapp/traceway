package com.tracewayapp.traceway.telemetry.store;

import com.tracewayapp.traceway.telemetry.model.MetricPoint;

import java.util.List;

/** metric_points. */
public interface MetricPointRepository {
    void insert(List<MetricPoint> points);
}
