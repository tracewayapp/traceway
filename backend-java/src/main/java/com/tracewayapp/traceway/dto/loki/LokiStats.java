package com.tracewayapp.traceway.dto.loki;

import com.tracewayapp.traceway.query.logql.LogStats;
import com.tracewayapp.traceway.query.text.QueryDuration;

/** What a query cost, as far as Grafana shows it. */
public record LokiStats(LokiStatsSummary summary) {
    static LokiStats of(LogStats stats, int returned) {
        double seconds = QueryDuration.seconds(stats.duration().toNanos());
        return new LokiStats(new LokiStatsSummary(perSecond(stats.bytes(), seconds), perSecond(stats.lines(), seconds),
                stats.bytes(), stats.lines(), seconds, returned));
    }

    private static long perSecond(long amount, double seconds) {
        return seconds > 0 ? (long) (amount / seconds) : 0;
    }
}
