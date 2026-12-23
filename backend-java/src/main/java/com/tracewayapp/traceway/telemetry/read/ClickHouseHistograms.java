package com.tracewayapp.traceway.telemetry.read;

import com.tracewayapp.traceway.db.clickhouse.ResultRows;
import com.tracewayapp.traceway.telemetry.histogram.Histogram;
import com.tracewayapp.traceway.telemetry.store.HistogramDimensions;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.function.Supplier;

/** Merges the rows of metric_histograms, or of its rollups per hour and day, in ClickHouse. */
public final class ClickHouseHistograms {
    /** How long the tables keep their rows, less a margin for parts the TTL has yet to drop. */
    private static final Duration MINUTE_TTL = Duration.ofDays(7);
    private static final Duration HOUR_TTL = Duration.ofDays(90);
    private static final String KEYS = "g";
    private static final String TOP_KEYS = "k";

    private ClickHouseHistograms() {}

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
    public static <C extends Collector> C collect(Query query, Supplier<C> collectors) {
        C collector = collectors.get();
        int groups = read(query, false, collector);
        if (query.groupBy().isEmpty() || query.maxGroups() <= 0 || groups <= query.maxGroups()) {
            return collector;
        }
        C busiest = collectors.get();
        read(query, true, busiest);
        return busiest;
    }

    private static int read(Query query, boolean busiest, Collector collector) {
        int keys = query.groupBy().size();
        Table table = table(query.window().from(), query.window().to());
        Sql where = Sql.of(table.name() + " WHERE ").add(named(query.window(), query.name())).add(query.matching());
        Sql sql = Sql.of("SELECT " + ClickHouseConditions.epochBucket("recorded_at", query.intervalMinutes() * 60L) + " AS bucket");
        query.groupBy().forEach(new Aliased(sql, KEYS, ", ")::add);
        sql.add(", sum(cnt) AS observed, sum(total) AS summed, min(min_val) AS smallest, max(max_val) AS largest, sum(zero_cnt) AS zeros,"
                + " (sumMap(buckets.1, buckets.2) AS merged).1 AS indexes, merged.2 AS counts,"
                + " sum(if(weight_squares > 0, weight_squares, cnt * 1000)) AS weights FROM ").add(where);
        if (busiest) {
            sql.add(" AND (");
            query.groupBy().forEach(key -> sql.add(key.equals(query.groupBy().getFirst()) ? "" : ", ").add(dimension(key)));
            sql.add(") IN (SELECT ");
            query.groupBy().forEach(new Aliased(sql, TOP_KEYS, "")::add);
            String aliases = names(TOP_KEYS, keys);
            // One more than asked for, so that a cut is noticed.
            sql.add(" FROM ").add(where).add(" GROUP BY " + aliases + " ORDER BY sum(cnt) DESC, " + aliases + " LIMIT ?)",
                    query.maxGroups() + 1);
        }
        String aliases = keys == 0 ? "" : names(KEYS, keys) + ", ";
        sql.add(" GROUP BY " + aliases + "bucket ORDER BY " + aliases + "bucket")
                .addIf(keys > 0 && query.maxGroups() > 0, " LIMIT ?", (query.maxGroups() + 1) * MetricReads.MAX_BUCKETS);
        return ClickHouseSql.read(sql, rows -> {
            Set<List<String>> groups = new HashSet<>();
            while (rows.next()) {
                List<String> values = new ArrayList<>(keys);
                for (int i = 0; i < keys; i++) {
                    values.add(rows.text(KEYS + i));
                }
                groups.add(values);
                collector.add(rows.number("bucket"), values, histogram(rows), table.grainSeconds());
            }
            return groups.size();
        });
    }

    /** Adds {@code expression AS alias0}, {@code expression AS alias1} and so on. */
    private static final class Aliased {
        private final Sql sql;
        private final String alias;
        private final String first;
        private int count;

        Aliased(Sql sql, String alias, String first) {
            this.sql = sql;
            this.alias = alias;
            this.first = first;
        }

        void add(String key) {
            sql.add(count == 0 ? first : ", ").add(dimension(key)).add(" AS " + alias + count++);
        }
    }

    private static String names(String alias, int count) {
        List<String> names = new ArrayList<>(Collections.nCopies(count, alias));
        names.replaceAll(new java.util.function.UnaryOperator<>() {
            private int next;

            @Override
            public String apply(String name) {
                return name + next++;
            }
        });
        return String.join(", ", names);
    }

    private static Histogram histogram(ResultRows row) {
        return Histogram.restore(row.decimal("observed"), row.decimal("summed"), row.decimal("smallest"), row.decimal("largest"),
                row.decimal("zeros"), row.list("indexes", index -> ((Number) index).doubleValue()).stream()
                        .mapToDouble(Double::doubleValue).toArray(), row.decimals("counts"), row.decimal("weights"));
    }

    static Sql named(Window window, String name) {
        return window.where().add(" AND name = ?", name);
    }
}
