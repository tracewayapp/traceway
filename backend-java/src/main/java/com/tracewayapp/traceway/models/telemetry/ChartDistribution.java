package com.tracewayapp.traceway.models.telemetry;

import java.util.List;

/**
 * How the numbers of an attribute are distributed.
 *
 * @param present the matching rows that carry the attribute
 * @param numeric those where it is a number
 * @param scale "log" when the bins cover equal ratios rather than widths; {@code binWidth} is then 0
 */
public record ChartDistribution(long present, long numeric, boolean integral, double min, double max, double avg, double sum,
        double p50, double p95, double p99, String scale, double binWidth, List<Bin> bins) {
    public record Bin(double start, double end, long count) {}
}
