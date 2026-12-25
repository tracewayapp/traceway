package com.tracewayapp.traceway.dto.synthetics;

import com.tracewayapp.traceway.models.synthetics.CheckResult;
import java.util.List;

/** The results of a monitor over time. */
public record CheckSeriesResponse(List<CheckResult.SeriesPoint> series) {}
