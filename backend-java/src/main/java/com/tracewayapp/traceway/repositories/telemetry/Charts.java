package com.tracewayapp.traceway.repositories.telemetry;

import com.tracewayapp.traceway.models.telemetry.ChartDistribution;
import com.tracewayapp.traceway.models.telemetry.ChartSeries;
import com.tracewayapp.traceway.models.telemetry.ChartStats;
import java.time.Instant;
import java.util.List;

/** The two charts of numbers the logs and the span explorer share. */
public final class Charts {
    private Charts() {}

    /** The buckets that hold a number, in time order. */
    public static <T> ChartSeries series(ChartReads<T> reads, T charted, long stepSeconds) {
        List<ChartStats> rows = reads.chartStats(charted, stepSeconds);
        return new ChartSeries(stepSeconds, rows.stream().mapToLong(ChartStats::present).sum(),
                rows.stream().mapToLong(ChartStats::numeric).sum(),
                rows.stream().filter(row -> row.numeric() > 0).map(ChartStats::finite)
                        .map(row -> new ChartSeries.Bucket(Instant.ofEpochSecond(row.bucket()), row.numeric(), row.sum(),
                                row.sum() / row.numeric(), row.min(), row.max(), row.p50(), row.p95(), row.p99()))
                        .sorted((a, b) -> a.start().compareTo(b.start())).toList());
    }

    /** {@code allowLog} lets values that span a wide range, such as durations, use logarithmic bins. */
    public static <T> ChartDistribution distribution(ChartReads<T> reads, T charted, int bins, boolean allowLog) {
        List<ChartStats> rows = reads.chartStats(charted, 0);
        long present = rows.stream().mapToLong(ChartStats::present).sum();
        if (rows.size() != 1 || rows.getFirst().numeric() == 0) {
            return new ChartDistribution(present, rows.stream().mapToLong(ChartStats::numeric).sum(), false, 0, 0, 0, 0, 0, 0, 0,
                    "linear", 0, List.of());
        }
        ChartStats row = rows.getFirst().finite();
        boolean integral = row.integral() == row.numeric();
        boolean log = allowLog && row.max() >= ChartBinning.LOG_RATIO * Math.max(row.min(), ChartBinning.LOG_FLOOR);
        ChartBinning binning = log ? ChartBinning.logarithmic(row.min(), row.max(), bins)
                : ChartBinning.nice(row.min(), row.max(), bins, integral);
        return new ChartDistribution(present, row.numeric(), integral, row.min(), row.max(), row.sum() / row.numeric(), row.sum(),
                row.p50(), row.p95(), row.p99(), log ? "log" : "linear", log ? 0 : binning.width(),
                binning.bins(reads.chartBins(charted, binning)));
    }
}
