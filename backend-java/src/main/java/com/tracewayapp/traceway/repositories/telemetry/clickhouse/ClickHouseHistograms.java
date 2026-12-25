package com.tracewayapp.traceway.repositories.telemetry.clickhouse;

import com.tracewayapp.traceway.config.ClickHouseStorage;
import com.tracewayapp.traceway.db.clickhouse.ResultRows;
import com.tracewayapp.traceway.models.telemetry.histogram.Histogram;
import com.tracewayapp.traceway.models.telemetry.search.Window;
import com.tracewayapp.traceway.repositories.telemetry.HistogramDimensions;
import com.tracewayapp.traceway.repositories.telemetry.MetricReads;
import com.tracewayapp.traceway.repositories.telemetry.Sql;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.function.Supplier;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import org.springframework.stereotype.Repository;

/** Merges the rows of metric_histograms, or of its rollups per hour and day, in ClickHouse. */
@Repository
@ClickHouseStorage
public class ClickHouseHistograms {
    /** How long the tables keep their rows, less a margin for parts the TTL has yet to drop. */
    private static final Duration MINUTE_TTL = Duration.ofDays(7);
    private static final Duration HOUR_TTL = Duration.ofDays(90);

    private final ClickHouseSql clickHouseSql;

    ClickHouseHistograms(ClickHouseSql clickHouseSql) {
        this.clickHouseSql = clickHouseSql;
    }

    /** Merges the histograms of each group and interval of a read. */
    public interface Collector {
        /** @param values the group's value of each tag */
        void add(long epochSeconds, List<String> values, Histogram histogram, int grainSeconds);
    }

    /**
     * @param matching conditions to add to the project, name and time ones
     * @param groupBy  the tags whose values make a group
     * @param maxGroups 0 for no limit
     */
    public record Query(Window window, String name, int intervalMinutes, Sql matching, List<String> groupBy, int maxGroups) {}

    private record Table(String name, int grainSeconds) {}

    /** A long range reads a rollup, and so does one that starts before the rows of the finer table end. */
    private static Table table(Instant from, Instant to) {
        Duration span = Duration.between(from, to);
        Duration age = Duration.between(from, Instant.now());
        if (span.compareTo(Duration.ofHours(72)) <= 0 && age.compareTo(MINUTE_TTL) < 0) {
            return new Table("metric_histograms", 60);
        }
        return span.compareTo(Duration.ofDays(60)) <= 0 && age.compareTo(HOUR_TTL) < 0 ? new Table("metric_histograms_1h", 3600)
                : new Table("metric_histograms_1d", 86400);
    }

    /** The value of a dimension, '' for a row without it. */
    public static Sql dimension(String key) {
        String column = HistogramDimensions.column(key);
        return column == null ? Sql.of("tags[?]", key) : Sql.of(column);
    }

    /**
     * Nearly every read has fewer groups than it may, so the plain query runs first. Only one that comes back with more is
     * repeated for the busiest groups: cut off by key, a breakdown would show the first pages of the alphabet.
     */
    public <C extends Collector> C collect(Query query, Supplier<C> collectors) {
        C collector = collectors.get();
        int groups = read(query, false, collector);
        if (query.groupBy().isEmpty() || query.maxGroups() <= 0 || groups <= query.maxGroups()) {
            return collector;
        }
        C busiest = collectors.get();
        read(query, true, busiest);
        return busiest;
    }

    private int read(Query query, boolean busiest, Collector collector) {
        List<Sql> dimensions = query.groupBy().stream().map(ClickHouseHistograms::dimension).toList();
        int keys = dimensions.size();
        Table table = table(query.window().from(), query.window().to());
        Sql where = Sql.of(table.name() + " WHERE ").add(named(query.window(), query.name())).add(query.matching());
        Sql sql = Sql.of("SELECT " + ClickHouseConditions.epochBucket("recorded_at", query.intervalMinutes() * 60L) + " AS bucket, ")
                .add(joined(dimensions, " AS g")).add(keys == 0 ? "" : ", ").add("""
                        sum(cnt) AS observed, sum(total) AS summed, min(min_val) AS smallest, max(max_val) AS largest,
                        sum(zero_cnt) AS zeros, (sumMap(buckets.1, buckets.2) AS merged).1 AS indexes, merged.2 AS counts,
                        sum(if(weight_squares > 0, weight_squares, cnt * 1000)) AS weights FROM\s""").add(where);
        if (busiest) {
            // One more than asked for, so that a cut is noticed.
            sql.add(" AND (").add(joined(dimensions, null)).add(") IN (SELECT ").add(joined(dimensions, " AS k")).add(" FROM ")
                    .add(where).add(" GROUP BY " + aliases("k", keys) + " ORDER BY sum(cnt) DESC, " + aliases("k", keys)
                            + " LIMIT ?)", query.maxGroups() + 1);
        }
        String groups = keys == 0 ? "bucket" : aliases("g", keys) + ", bucket";
        sql.add(" GROUP BY " + groups + " ORDER BY " + groups)
                .addIf(keys > 0 && query.maxGroups() > 0, " LIMIT ?", (query.maxGroups() + 1) * MetricReads.MAX_BUCKETS);
        return clickHouseSql.read(sql, rows -> {
            Set<List<String>> seen = new HashSet<>();
            while (rows.next()) {
                List<String> values = new ArrayList<>(keys);
                for (int i = 0; i < keys; i++) {
                    values.add(rows.text("g" + i));
                }
                seen.add(values);
                collector.add(rows.number("bucket"), values, histogram(rows), table.grainSeconds());
            }
            return seen.size();
        });
    }

    /** The expressions with commas between them, each followed by {@code alias} and its position unless that is null. */
    private static Sql joined(List<Sql> expressions, String alias) {
        Sql sql = Sql.of("");
        for (int i = 0; i < expressions.size(); i++) {
            sql.add(i == 0 ? "" : ", ").add(expressions.get(i)).add(alias == null ? "" : alias + i);
        }
        return sql;
    }

    private static String aliases(String alias, int count) {
        return IntStream.range(0, count).mapToObj(i -> alias + i).collect(Collectors.joining(", "));
    }

    private static Histogram histogram(ResultRows row) {
        return Histogram.restore(row.decimal("observed"), row.decimal("summed"), row.decimal("smallest"), row.decimal("largest"),
                row.decimal("zeros"), row.list("indexes", index -> ((Number) index).intValue()), row.decimals("counts"), row.decimal("weights"));
    }

    static Sql named(Window window, String name) {
        return Sql.within(window).add(" AND name = ?", name);
    }
}
