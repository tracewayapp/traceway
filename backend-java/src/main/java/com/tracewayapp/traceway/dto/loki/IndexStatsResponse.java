package com.tracewayapp.traceway.dto.loki;

import com.tracewayapp.traceway.query.logql.IndexStats;

/** An estimate of what a query reads, which Grafana shows before running it. */
public record IndexStatsResponse(long streams, long chunks, long bytes, long entries) {
    public static IndexStatsResponse of(IndexStats stats) {
        return new IndexStatsResponse(stats.streams(), stats.chunks(), stats.bytes(), stats.entries());
    }
}
