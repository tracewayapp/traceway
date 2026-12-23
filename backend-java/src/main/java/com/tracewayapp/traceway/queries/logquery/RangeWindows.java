package com.tracewayapp.traceway.queries.logquery;

import com.tracewayapp.traceway.queries.promql.engine.Interruption;
import com.tracewayapp.traceway.queries.promql.engine.StoredSeries;
import com.tracewayapp.traceway.queries.promql.labels.Labels;
import com.tracewayapp.traceway.queries.text.GoDuration;
import java.util.Arrays;

/** Draws the windows of a range aggregation over the samples of one series after another. */
final class RangeWindows {
    /** Aggregates the samples from {@code low} up to but not including {@code high}. */
    private interface Window {
        double value(int low, int high);
    }

    private final RangeAggregation aggregation;
    /** The evaluation times in milliseconds. */
    private final long[] times;
    private final Interruption interruption;

    RangeWindows(RangeAggregation aggregation, long[] times, Interruption interruption) {
        this.aggregation = aggregation;
        this.times = times;
        this.interruption = interruption;
    }

    /** The value at every evaluation time whose window holds a sample. */
    StoredSeries evaluate(Labels labels, Samples samples) {
        samples.sort();
        Window window = window(samples);
        long[] at = new long[times.length];
        double[] values = new double[times.length];
        int count = 0;
        int low = 0;
        int high = 0;
        for (int i = 0; i < times.length && low < samples.size(); i++) {
            if (i % 1024 == 0) {
                interruption.check("range aggregation");
            }
            long end = times[i] * GoDuration.MILLISECOND - aggregation.offset();
            while (low < samples.size() && samples.time(low) <= end - aggregation.range()) {
                low++;
            }
            high = Math.max(low, high);
            while (high < samples.size() && samples.time(high) <= end) {
                high++;
            }
            if (high > low) {
                at[count] = times[i];
                values[count++] = window.value(low, high);
            }
        }
        return new StoredSeries(labels, Arrays.copyOf(at, count), Arrays.copyOf(values, count));
    }

    private Window window(Samples samples) {
        return switch (aggregation.function()) {
            case "first_over_time" -> (low, _) -> samples.value(low);
            case "last_over_time" -> (_, high) -> samples.value(high - 1);
            case "quantile_over_time" -> {
                WindowRanks ranks = new WindowRanks(samples);
                yield (low, high) -> ranks.quantile(low, high, aggregation.parameter());
            }
            default -> {
                WindowStats stats = new WindowStats(samples);
                yield (low, high) -> summary(stats.of(low, high));
            }
        };
    }

    private double summary(WindowStats.Summary window) {
        return switch (aggregation.function()) {
            case "min_over_time" -> window.min();
            case "max_over_time" -> window.max();
            case "avg_over_time" -> window.mean();
            case "stdvar_over_time" -> window.variance();
            case "stddev_over_time" -> Math.sqrt(window.variance());
            case "rate", "bytes_rate" -> window.sum() / GoDuration.seconds(aggregation.range());
            default -> window.sum();
        };
    }
}
