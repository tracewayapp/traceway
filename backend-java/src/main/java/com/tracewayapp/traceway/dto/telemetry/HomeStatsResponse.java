package com.tracewayapp.traceway.dto.telemetry;

/** The last 24 hours of a project against the 24 before. */
public record HomeStatsResponse(Comparison requests, Comparison exceptions, Comparison memoryUsage, Comparison cpuUsage) {

    public record Comparison(double current, double previous, double percentChange) {
        public static Comparison of(double current, double previous) {
            return new Comparison(current, previous, previous == 0 ? 0 : (current - previous) / previous * 100);
        }
    }
}
