package com.tracewayapp.traceway.telemetry.read;

import java.time.Instant;
import java.util.List;

/** The two charts of numbers the logs and the span explorer share ({@code controllers/chart.go}). */
public final class Charts {
    private Charts() {}

    public record Bucket(Instant start, long count, double sum, double avg, double min, double max, double p50, double p95,
                         double p99) {}

    /** {@code present} counts the matching rows that carry the value, {@code numeric} those where it is a number. */
    public record Series(long intervalSeconds, long present, long numeric, List<Bucket> buckets) {}

    /** {@code scale} is "log" when the bins cover equal ratios rather than widths; {@code binWidth} is then 0. */
    public record Distribution(long present, long numeric, boolean integral, double min, double max, double avg, double sum,
                               double p50, double p95, double p99, String scale, double binWidth, List<ChartBinning.Bin> bins) {}

    /** The buckets that hold a number, in time order. */
    public static <T> Series series(ChartReads<T> reads, T charted, long stepSeconds) {
        List<ChartStats> rows = reads.chartStats(charted, stepSeconds);
        return new Series(stepSeconds, rows.stream().mapToLong(ChartStats::present).sum(),
                rows.stream().mapToLong(ChartStats::numeric).sum(),
                rows.stream().filter(row -> row.numeric() > 0).map(ChartStats::finite)
                        .map(row -> new Bucket(Instant.ofEpochSecond(row.bucket()), row.numeric(), row.sum(),
                                row.sum() / row.numeric(), row.min(), row.max(), row.p50(), row.p95(), row.p99()))
                        .sorted((a, b) -> a.start().compareTo(b.start())).toList());
    }

    /** {@code allowLog} lets values that span a wide range, such as durations, use logarithmic bins. */
    public static <T> Distribution distribution(ChartReads<T> reads, T charted, int bins, boolean allowLog) {
        List<ChartStats> rows = reads.chartStats(charted, 0);
        long present = rows.stream().mapToLong(ChartStats::present).sum();
        if (rows.size() != 1 || rows.getFirst().numeric() == 0) {
            return new Distribution(present, rows.stream().mapToLong(ChartStats::numeric).sum(), false, 0, 0, 0, 0, 0, 0, 0,
                    "linear", 0, List.of());
        }
        ChartStats row = rows.getFirst().finite();
        boolean integral = row.integral() == row.numeric();
        boolean log = allowLog && row.max() >= ChartBinning.LOG_RATIO * Math.max(row.min(), ChartBinning.LOG_FLOOR);
        ChartBinning binning = log ? ChartBinning.logarithmic(row.min(), row.max(), bins)
                : ChartBinning.nice(row.min(), row.max(), bins, integral);
        return new Distribution(present, row.numeric(), integral, row.min(), row.max(), row.sum() / row.numeric(), row.sum(),
                row.p50(), row.p95(), row.p99(), log ? "log" : "linear", log ? 0 : binning.width(),
                binning.bins(reads.chartBins(charted, binning)));
    }
}
