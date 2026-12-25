package com.tracewayapp.traceway.dto.slo;

import com.tracewayapp.traceway.models.telemetry.SliBucket;
import java.util.List;

/** The good and total events of an objective over time. */
public record SloSeriesResponse(List<SliBucket> buckets) {}
