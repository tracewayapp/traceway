package com.tracewayapp.traceway.dto.metrics;

import com.tracewayapp.traceway.models.telemetry.MetricExemplar;
import java.util.List;

/** Sessions that had the worst values of a distribution. */
public record MetricExemplarsResponse(List<MetricExemplar> exemplars) {}
