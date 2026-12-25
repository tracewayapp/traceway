package com.tracewayapp.traceway.dto.telemetry;

import com.tracewayapp.traceway.models.telemetry.ChartSeries;
import java.util.List;

/**
 * The numbers of an attribute over time.
 *
 * @param present the matching rows that carry the attribute
 * @param numeric those where it is a number
 */
public record ChartSeriesResponse(long intervalSeconds, long present, long numeric, List<ChartSeries.Bucket> buckets) {
    public static ChartSeriesResponse of(ChartSeries chart) {
        return new ChartSeriesResponse(chart.intervalSeconds(), chart.present(), chart.numeric(), chart.buckets());
    }
}
