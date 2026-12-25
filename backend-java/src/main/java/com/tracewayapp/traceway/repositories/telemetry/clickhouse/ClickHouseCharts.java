package com.tracewayapp.traceway.repositories.telemetry.clickhouse;

import com.tracewayapp.traceway.config.ClickHouseStorage;
import com.tracewayapp.traceway.models.telemetry.ChartStats;
import com.tracewayapp.traceway.repositories.telemetry.ChartBinning;
import com.tracewayapp.traceway.repositories.telemetry.Sql;
import java.util.List;
import org.springframework.stereotype.Repository;

/** Aggregates over a query of {@code (bucket, num, v)} rows: {@code num} says whether the value is a number, {@code v} is it. */
@Repository
@ClickHouseStorage
class ClickHouseCharts {
    /**
     * Turns the text column {@code raw} into {@code num} and {@code v}: a JSON number that fits a double. "Optional" is spelled
     * {0,1}, since a literal ? is a placeholder.
     */
    static final String NUMBER = "match(raw, '^-{0,1}(0|[1-9][0-9]*)([.][0-9]+){0,1}([eE][-+]{0,1}[0-9]+){0,1}$')"
            + " AND isFinite(toFloat64OrZero(raw)) AS num, if(num, toFloat64OrZero(raw), 0) AS v";

    private final ClickHouseSql clickHouseSql;

    ClickHouseCharts(ClickHouseSql clickHouseSql) {
        this.clickHouseSql = clickHouseSql;
    }

    static String bucket(String column, long stepSeconds) {
        return stepSeconds <= 0 ? "toInt64(0)" : ClickHouseConditions.epochBucket(column, stepSeconds);
    }

    List<ChartStats> stats(Sql values, String settings) {
        return clickHouseSql.list(Sql.of("""
                SELECT bucket, count() AS present, countIf(num) AS numeric, countIf(num AND v = floor(v)) AS integral,
                    sumIf(v, num) AS total, minIf(v, num) AS lowest, maxIf(v, num) AS highest,
                    quantilesIf(0.5, 0.95, 0.99)(v, num) AS q
                FROM (""").add(values).add(") GROUP BY bucket" + settings), row -> {
                    ChartStats stats = new ChartStats(row.number("bucket"), row.number("present"), row.number("numeric"),
                            row.number("integral"), row.decimal("total"), row.decimal("lowest"), row.decimal("highest"), 0, 0, 0);
                    double[] quantiles = row.decimals("q");
                    return stats.numeric() == 0 || quantiles.length != 3 ? stats
                            : stats.withPercentiles(quantiles[0], quantiles[1], quantiles[2]);
                });
    }

    List<ChartBinning.Counted> bins(Sql values, ChartBinning binning, String settings) {
        return clickHouseSql.list(Sql.of("SELECT greatest(0, least(toInt64(").add(binning.index("v", "greatest(v, ?)"))
                .add("), ?)) AS bin, count() AS counted FROM (", binning.count() - 1).add(values)
                .add(") WHERE num GROUP BY bin" + settings),
                row -> new ChartBinning.Counted(row.integer("bin"), row.number("counted")));
    }
}
