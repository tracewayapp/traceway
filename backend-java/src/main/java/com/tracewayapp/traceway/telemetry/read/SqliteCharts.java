package com.tracewayapp.traceway.telemetry.read;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.DoubleUnaryOperator;

/** Aggregates over a query of {@code (bucket, v)} rows, {@code v} being NULL where the value is not a number. */
final class SqliteCharts {
    private SqliteCharts() {}

    private static final double[] QUANTILES = {0.5, 0.95, 0.99};

    /**
     * Turns the text column {@code raw} into a number, or NULL when it is not a JSON number. {@code json_valid} alone would
     * accept the whitespace JSON allows around a value, and a number too large for a double reads as infinity, which no bin,
     * sum or JSON answer can hold.
     */
    static final String NUMBER = "CASE WHEN raw NOT GLOB '*[^0-9eE.+-]*' AND json_valid(raw)"
            + " AND json_type(raw) IN ('integer', 'real') AND abs(CAST(raw AS REAL)) <= 1.7976931348623157e308"
            + " THEN CAST(raw AS REAL) END";

    static String bucket(String column, long stepSeconds) {
        return stepSeconds <= 0 ? "0" : "(CAST(strftime('%s', " + column + ") AS INTEGER) / " + stepSeconds + ") * " + stepSeconds;
    }

    static List<ChartStats> stats(Sql values) {
        List<ChartStats> stats = Sql.of("""
                SELECT bucket, COUNT(*) AS present, COUNT(v) AS numeric,
                    COUNT(CASE WHEN v = CAST(v AS INTEGER) THEN 1 END) AS integral, COALESCE(SUM(v), 0) AS sum,
                    COALESCE(MIN(v), 0) AS min, COALESCE(MAX(v), 0) AS max
                FROM (""").add(values).add(") GROUP BY bucket")
                .list(row -> new ChartStats(row.number("bucket"), row.number("present"), row.number("numeric"),
                        row.number("integral"), row.decimal("sum"), row.decimal("min"), row.decimal("max"), 0, 0, 0));
        Map<Long, SortedValues> sorted = sortedValues(values);
        return stats.stream().map(row -> row.numeric() == 0 || !sorted.containsKey(row.bucket()) ? row
                : row.withPercentiles(sorted.get(row.bucket()).applyAsDouble(QUANTILES[0]),
                        sorted.get(row.bucket()).applyAsDouble(QUANTILES[1]),
                        sorted.get(row.bucket()).applyAsDouble(QUANTILES[2]))).toList();
    }

    /**
     * The values around the positions the percentiles interpolate between, since SQLite has no quantile aggregate. The
     * positions are those of the count read with them: a record stored between two reads moves every position.
     */
    private record SortedValues(long count, Map<Long, Double> at) implements DoubleUnaryOperator {
        @Override
        public double applyAsDouble(double quantile) {
            double position = (count - 1) * quantile;
            long lower = (long) Math.floor(position);
            double fraction = position - lower;
            double low = at.getOrDefault(lower, 0.0);
            return lower + 1 >= count || fraction == 0 ? low : low + fraction * (at.getOrDefault(lower + 1, 0.0) - low);
        }
    }

    private static Map<Long, SortedValues> sortedValues(Sql values) {
        List<String> positions = new ArrayList<>();
        for (double quantile : QUANTILES) {
            String lower = "CAST((n - 1) * " + quantile + " AS INTEGER)";
            positions.add(lower);
            positions.add(lower + " + 1");
        }
        return Sql.of("""
                SELECT bucket, n, rn, v FROM (
                    SELECT bucket, v, ROW_NUMBER() OVER (PARTITION BY bucket ORDER BY v) - 1 AS rn,
                        COUNT(*) OVER (PARTITION BY bucket) AS n
                    FROM (""").add(values).add(") WHERE v IS NOT NULL) WHERE rn IN (" + String.join(", ", positions) + ")")
                .read(rows -> {
                    Row row = new Row(rows);
                    Map<Long, SortedValues> sorted = new HashMap<>();
                    while (rows.next()) {
                        long count = row.number("n");
                        sorted.computeIfAbsent(row.number("bucket"), bucket -> new SortedValues(count, new HashMap<>()))
                                .at().put(row.number("rn"), row.decimal("v"));
                    }
                    return sorted;
                });
    }

    static List<ChartBinning.Counted> bins(Sql values, ChartBinning binning) {
        return Sql.of("SELECT max(0, min(CAST(").add(binning.index("v", "max"))
                .add(" AS INTEGER), ?)) AS bin, COUNT(*) AS count FROM (", binning.count() - 1).add(values)
                .add(") WHERE v IS NOT NULL GROUP BY bin")
                .list(row -> new ChartBinning.Counted(row.integer("bin"), row.number("count")));
    }
}
