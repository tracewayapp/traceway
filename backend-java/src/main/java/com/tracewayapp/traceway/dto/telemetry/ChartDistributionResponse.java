package com.tracewayapp.traceway.dto.telemetry;

import com.tracewayapp.traceway.models.telemetry.ChartDistribution;
import java.util.List;

/**
 * How the numbers of an attribute are distributed.
 *
 * @param scale {@code log} when the bins cover equal ratios rather than widths; {@code binWidth} is then 0
 */
public record ChartDistributionResponse(long present, long numeric, boolean integral, double min, double max, double avg,
        double sum, double p50, double p95, double p99, String scale, double binWidth, List<ChartDistribution.Bin> bins) {
    public static ChartDistributionResponse of(ChartDistribution chart) {
        return new ChartDistributionResponse(chart.present(), chart.numeric(), chart.integral(), chart.min(), chart.max(),
                chart.avg(), chart.sum(), chart.p50(), chart.p95(), chart.p99(), chart.scale(), chart.binWidth(), chart.bins());
    }
}
