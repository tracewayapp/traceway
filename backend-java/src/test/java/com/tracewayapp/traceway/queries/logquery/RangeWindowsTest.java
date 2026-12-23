package com.tracewayapp.traceway.queries.logquery;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;

import com.tracewayapp.traceway.queries.promql.engine.Interruption;
import com.tracewayapp.traceway.queries.promql.labels.Labels;
import java.time.Duration;
import java.util.Arrays;
import java.util.function.IntToDoubleFunction;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/** The cases of Go's windows_test.go. */
class RangeWindowsTest {
    private static final double INFINITY = Double.POSITIVE_INFINITY;

    private static double[] evaluate(String function, Duration range, long[] times, Samples samples) {
        RangeAggregation aggregation = new RangeAggregation(function, 0.95, null, range.toNanos(), 0, null);
        return new RangeWindows(aggregation, times, Interruption.after(Duration.ofSeconds(10))).evaluate(Labels.EMPTY, samples).values();
    }

    private static Samples samples(int count, long spacing, IntToDoubleFunction value) {
        Samples samples = new Samples();
        for (int i = 0; i < count; i++) {
            samples.add(i * spacing, value.applyAsDouble(i));
        }
        return samples;
    }

    /** Of a window that holds all the values. */
    private static double one(String function, double... values) {
        return evaluate(function, Duration.ofSeconds(1), new long[] {0}, samples(values.length, 0, i -> values[i]))[0];
    }

    private static double[] filled(IntToDoubleFunction value) {
        return IntStream.range(0, 256).mapToDouble(value).toArray();
    }

    private static double expected(String function, double[] window) {
        double[] sorted = window.clone();
        Arrays.sort(sorted);
        double sum = Arrays.stream(window).sum();
        double squares = Arrays.stream(window).map(v -> v * v).sum();
        double n = window.length;
        double rank = 0.95 * (n - 1);
        int i = (int) rank;
        return switch (function) {
            case "sum_over_time" -> sum;
            case "avg_over_time" -> sum / n;
            case "stdvar_over_time" -> squares / n - sum * sum / n / n;
            case "min_over_time" -> sorted[0];
            case "max_over_time" -> sorted[sorted.length - 1];
            default -> sorted[i] + (rank - i) * (sorted[i + 1] - sorted[i]);
        };
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "sum_over_time", "avg_over_time", "stdvar_over_time", "min_over_time", "max_over_time", "quantile_over_time"
    })
    void overlappingWindows(String function) {
        long[] times = {501, 502, 600, 779, 900, 1199, 1600};
        IntToDoubleFunction value = i -> i * 37 % 109;
        double[] got = evaluate(function, Duration.ofMillis(500), times, samples(1200, 1_000_000, value));
        double[] want = Arrays.stream(times).mapToDouble(t ->
            expected(function, IntStream.range((int) t - 499, (int) Math.min(t + 1, 1200)).mapToDouble(value).toArray())).toArray();
        assertArrayEquals(want, got, 1e-8);
    }

    @ParameterizedTest
    @ValueSource(strings = {"sum_over_time", "avg_over_time"})
    void aValueThatLeftTheWindowDoesNotAffectIt(String function) {
        Samples apart = samples(2, 1_000_000, i -> i == 0 ? 1e16 : 1);
        assertArrayEquals(new double[] {1e16, 1}, evaluate(function, Duration.ofMillis(1), new long[] {0, 1}, apart));
    }

    @Test
    void extremes() {
        assertEquals(1e308, one("avg_over_time", filled(_ -> 1e308)), 1e296);
        assertEquals(2.5e305, one("stdvar_over_time", filled(i -> i / 128 * 1e153)), 2.5e293);
        double[] undefined = filled(_ -> Double.NaN);
        assertEquals(Double.NaN, one("min_over_time", undefined));
        assertEquals(Double.NaN, one("max_over_time", undefined));
        undefined[10] = 5;
        assertEquals(5, one("min_over_time", undefined));
        assertEquals(5, one("max_over_time", undefined));
    }

    @ParameterizedTest
    @ValueSource(doubles = {INFINITY, -INFINITY, Double.NaN})
    void nonfiniteValues(double value) {
        assertEquals(Double.NaN, one("stdvar_over_time", value));
        assertEquals(Double.NaN, one("stddev_over_time", value));
        assertEquals(value, one("avg_over_time", value, value));
        assertEquals(Double.NaN, one("avg_over_time", INFINITY, -INFINITY));
    }
}
