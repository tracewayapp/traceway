package com.tracewayapp.traceway.repositories.telemetry;

import com.tracewayapp.traceway.models.telemetry.ChartDistribution;
import com.tracewayapp.traceway.models.telemetry.ChartStats;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The scenarios of {@code shared/chart_test.go}. */
class ChartsTest {
    private static int bin(ChartBinning binning, double value) {
        double at = binning.log() ? Math.log10(Math.max(value, binning.edge(0))) : value;
        return Math.clamp((long) Math.floor((at - binning.start()) / binning.width()), 0, binning.count() - 1);
    }

    @ParameterizedTest(name = "{0}")
    @CsvSource({
        "round edges, 3.2, 97.1, 10, false, 0, 10, 10",
        "negative values, -2.5, 100, 5, false, -25, 25, 6",
        "whole numbers never get fractional bins, 1, 4, 40, true, 1, 1, 4",
        "one value, 7, 7, 40, true, 7, 1, 1",
        "one fractional value, 0.25, 0.25, 40, false, -0.25, 1, 1",
        "small fractions, 0.001, 0.004, 3, false, 0.001, 0.001, 4"})
    void picksRoundBins(String name, double min, double max, int target, boolean integral, double start, double width, int count) {
        ChartBinning binning = ChartBinning.nice(min, max, target, integral);
        assertEquals(start, binning.start(), 1e-12);
        assertEquals(width, binning.width(), 1e-12);
        assertEquals(count, binning.count());
        assertEquals(0, bin(binning, min));
        assertEquals(count - 1, bin(binning, max));
    }

    @Test
    void splitsDecadesEvenly() {
        ChartBinning binning = ChartBinning.logarithmic(0.5, 2000, 40);
        assertTrue(binning.log() && binning.width() == 0.1 && binning.count() <= 40, binning.toString());
        assertTrue(binning.edge(0) <= 0.5 && binning.edge(binning.count()) >= 2000);
        for (int i = 0; i < binning.count(); i++) {
            assertEquals(Math.pow(10, 0.1), binning.edge(i + 1) / binning.edge(i), 1e-9);
        }
        ChartBinning wide = ChartBinning.logarithmic(0.001, 1e9, 40);
        assertTrue(wide.count() <= 40 && wide.width() == 0.5, wide.toString());
    }

    @Test
    void coversARangeThatOverflows() {
        ChartBinning binning = ChartBinning.nice(-1e308, 1e308, 40, false);
        assertEquals(40, binning.count());
        assertTrue(Double.isFinite(binning.width()) && binning.width() > 0);
        assertTrue(binning.edge(0) <= -1e308 && binning.edge(40) >= 1e308 * (1 - 1e-9));
    }

    @Test
    void keepsStatisticsInsideWhatJsonCarries() {
        ChartStats stats = new ChartStats(60, 2, 2, 0, Double.POSITIVE_INFINITY, -1e308, 1e308, Double.NaN,
                Double.POSITIVE_INFINITY, Double.NEGATIVE_INFINITY).finite();
        assertEquals(new ChartStats(60, 2, 2, 0, Double.MAX_VALUE, -1e308, 1e308, 0, Double.MAX_VALUE, -Double.MAX_VALUE), stats);
    }

    @Test
    void laysEveryBin() {
        List<ChartDistribution.Bin> bins = new ChartBinning(0, 10, 3, false)
                .bins(List.of(new ChartBinning.Counted(0, 2), new ChartBinning.Counted(2, 1), new ChartBinning.Counted(9, 5)));
        assertEquals(List.of(new ChartDistribution.Bin(0, 10, 2), new ChartDistribution.Bin(10, 20, 0),
                new ChartDistribution.Bin(20, 30, 1)), bins);
    }
}
