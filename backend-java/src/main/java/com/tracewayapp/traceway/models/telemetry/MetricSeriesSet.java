package com.tracewayapp.traceway.models.telemetry;

import java.util.List;
import java.util.Map;
import java.util.UUID;

/** The series one metric of one project has in storage. */
public record MetricSeriesSet(UUID projectId, String name, List<Map<String, String>> dims) {}
