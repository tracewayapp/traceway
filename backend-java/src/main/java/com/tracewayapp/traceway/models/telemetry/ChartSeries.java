package com.tracewayapp.traceway.models.telemetry;

import java.time.Instant;
import java.util.List;

/**
 * The numbers of an attribute over time.
 *
 * @param present the matching rows that carry the attribute
 * @param numeric those where it is a number
 * @param buckets the ones that hold a number, in time order
 */
public record ChartSeries(long intervalSeconds, long present, long numeric, List<Bucket> buckets) {
    public record Bucket(Instant start, long count, double sum, double avg, double min, double max, double p50, double p95,
            double p99) {}
}
