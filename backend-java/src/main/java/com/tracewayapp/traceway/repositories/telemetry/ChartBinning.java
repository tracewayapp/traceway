package com.tracewayapp.traceway.repositories.telemetry;

import com.tracewayapp.traceway.models.telemetry.ChartDistribution;
import com.tracewayapp.traceway.repositories.telemetry.embedded.EmbeddedDialect;
import com.tracewayapp.traceway.util.PortableMath;
import java.util.List;
import java.util.stream.IntStream;

/**
 * The bins a distribution is counted in: {@code count} of equal width from {@code start}. A logarithmic one splits log10 of
 * the values, so every bin covers the same ratio and a latency distribution stays readable when a few requests take a
 * hundred times longer than the rest.
 */
public record ChartBinning(double start, double width, int count, boolean log) {
    static final int DEFAULT_BINS = 40;
    static final int MIN_BINS = 5;
    static final int MAX_BINS = 200;

    /** How far apart the smallest and the largest duration must be for logarithmic bins. */
    static final double LOG_RATIO = 20;
    /** Where logarithmic bins start at the lowest, so a span that took no measurable time still has a bin. */
    static final double LOG_FLOOR = 0.001;

    private static final double[] BINS_PER_DECADE = {20, 10, 5, 4, 2, 1};
    private static final double[] NICE_STEPS = {1, 2, 2.5, 5, 10};

    /** How many values fall into the bin at {@code index}. */
    public record Counted(int index, long count) {}

    public static int bins(int requested) {
        return Math.clamp(requested == 0 ? DEFAULT_BINS : requested, MIN_BINS, MAX_BINS);
    }

    /** Round edges near the target count. Whole numbers get whole bins, so no bin is one that nothing can fall into. */
    static ChartBinning nice(double min, double max, int target, boolean integral) {
        if (!(max > min)) {
            return new ChartBinning(integral ? Math.floor(min) : min - 0.5, 1, 1, false);
        }
        if (Double.isInfinite(max - min)) {
            // Values almost as far apart as a double reaches: the range itself overflows, so the width is taken from halves.
            return new ChartBinning(min, max / target - min / target, target, false);
        }
        double width = niceStep((max - min) / target);
        if (integral && width < 1) {
            width = 1;
        }
        double start = Math.floor(min / width) * width;
        return new ChartBinning(start, width, Math.max((int) Math.floor((max - start) / width) + 1, 1), false);
    }

    /** As many bins per decade as fit the target, so the edges repeat the same steps in every decade. */
    static ChartBinning logarithmic(double min, double max, int target) {
        double low = PortableMath.log10(Math.max(min, LOG_FLOOR));
        double high = PortableMath.log10(Math.max(max, LOG_FLOOR));
        ChartBinning binning = null;
        for (double perDecade : BINS_PER_DECADE) {
            double start = Math.floor(low * perDecade) / perDecade;
            binning = new ChartBinning(start, 1 / perDecade, (int) Math.floor((high - start) * perDecade + 1e-9) + 1, true);
            if (binning.count <= target) {
                break;
            }
        }
        return binning;
    }

    private static double niceStep(double raw) {
        if (raw <= 0 || Double.isInfinite(raw) || Double.isNaN(raw)) {
            return 1;
        }
        double base = PortableMath.pow(10, Math.floor(PortableMath.log10(raw)));
        for (double step : NICE_STEPS) {
            if (raw <= step * base * (1 + 1e-9)) {
                return step * base;
            }
        }
        return 10 * base;
    }

    /** Where a bin starts, in the units of the values; the one at {@code count} is where the last bin ends. */
    double edge(int index) {
        double edge = start + index * width;
        return log ? PortableMath.pow(10, edge) : edge;
    }

    /**
     * Which bin the SQL expression {@code value} falls into, before clamping. {@code atLeast} is the larger of the value and
     * a placeholder, in the store's dialect.
     */
    public Sql index(String value, String atLeast) {
        return log ? Sql.of("floor((log10(" + atLeast + ") - ?) / ?)", edge(0), start, width)
                : Sql.of("floor((" + value + " - ?) / ?)", start, width);
    }

    /** The numbers of a query of {@code (bucket, v)} rows, counted per {@code bin}. */
    public Sql counts(Sql values, EmbeddedDialect dialect) {
        Sql index = index("v", dialect.greatest("v", "?"));
        String clamped = dialect.greatest("0", dialect.least("CAST(" + index.text() + " AS BIGINT)", "?"));
        return Sql.of("SELECT " + clamped + " AS bin, COUNT(*) AS count FROM (", index.args().toArray())
                .add("", count - 1).add(values).add(") AS chart WHERE v IS NOT NULL GROUP BY bin");
    }

    /** Every bin, empty ones included, so the axis is continuous. */
    List<ChartDistribution.Bin> bins(List<Counted> counted) {
        long[] counts = new long[count];
        for (Counted row : counted) {
            if (row.index() >= 0 && row.index() < count) {
                counts[row.index()] += row.count();
            }
        }
        return IntStream.range(0, count).mapToObj(i -> new ChartDistribution.Bin(edge(i), edge(i + 1), counts[i])).toList();
    }
}
