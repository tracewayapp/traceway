package com.tracewayapp.traceway.queries.tracequery;

/**
 * What one query may read and keep.
 *
 * @param spans stored spans read
 * @param traceSpans spans of one trace, and {@code traceBytes} their payloads
 * @param points of all series together, and {@code labelBytes} their labels
 */
record TraceLimits(int spans, int traceSpans, long traceBytes, int series, int points, int labelBytes) {
    static final TraceLimits DEFAULT = new TraceLimits(5_000_000, 100_000, 64L << 20, 10_000, 1_000_000, 32 << 20);

    TraceLimits withSpans(int max) {
        return new TraceLimits(max, traceSpans, traceBytes, series, points, labelBytes);
    }

    TraceLimits withGrid(int maxSeries, int maxPoints) {
        return new TraceLimits(spans, traceSpans, traceBytes, maxSeries, maxPoints, labelBytes);
    }
}
