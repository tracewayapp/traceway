package com.tracewayapp.traceway.dto.metrics;

import com.tracewayapp.traceway.json.OmitEmpty;
import com.tracewayapp.traceway.models.telemetry.TimePoint;
import java.util.List;
import java.util.Map;

/**
 * The series of one query.
 *
 * @param series the points by the value of the tag, or by the labels of a query source
 * @param truncatedGroups there were more series than a widget shows
 */
public record MetricQueryResult(
    String name, String unit, Map<String, List<TimePoint>> series, @OmitEmpty boolean truncatedGroups) {}
