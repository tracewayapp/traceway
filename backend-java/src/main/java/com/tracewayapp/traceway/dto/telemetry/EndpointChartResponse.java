package com.tracewayapp.traceway.dto.telemetry;

import com.tracewayapp.traceway.models.telemetry.EndpointChart;
import java.util.List;

/** The largest endpoints over time, and one series for the rest. */
public record EndpointChartResponse(List<String> endpoints, List<EndpointChart.Point> series) {
    public static EndpointChartResponse of(EndpointChart chart) {
        return new EndpointChartResponse(chart.endpoints(), chart.series());
    }
}
