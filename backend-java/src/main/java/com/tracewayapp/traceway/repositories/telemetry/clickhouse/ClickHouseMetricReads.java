package com.tracewayapp.traceway.repositories.telemetry.clickhouse;

import com.tracewayapp.traceway.config.ClickHouseStorage;
import com.tracewayapp.traceway.models.telemetry.DiscoveredMetric;
import com.tracewayapp.traceway.models.telemetry.TimePoint;
import com.tracewayapp.traceway.models.telemetry.search.Window;
import com.tracewayapp.traceway.repositories.telemetry.MetricGroups;
import com.tracewayapp.traceway.repositories.telemetry.MetricReads;
import com.tracewayapp.traceway.repositories.telemetry.Sql;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.UUID;
import org.springframework.stereotype.Repository;

/** Reads metric_points and, for longer ranges, its rollups per minute, hour and day. */
@Repository
@ClickHouseStorage
public class ClickHouseMetricReads implements MetricReads {
    /** How far before the range a rate looks for the sample its first increase is counted from. */
    private static final Duration RATE_LOOKBACK = Duration.ofMinutes(10);
    private static final String HAS_SERVER = " AND tags['server_name'] != ''";

    private final ClickHouseSql clickHouseSql;

    ClickHouseMetricReads(ClickHouseSql clickHouseSql) {
        this.clickHouseSql = clickHouseSql;
    }

    enum Table {
        RAW("metric_points", 0), MINUTE("metric_points_1m", 1), HOUR("metric_points_1h", 60), DAY("metric_points_1d", 24 * 60);

        final String table;
        final int stepMinutes;

        Table(String table, int stepMinutes) {
            this.table = table;
            this.stepMinutes = stepMinutes;
        }

        static Table of(Window window) {
            long seconds = Duration.between(window.from(), window.to()).toNanos();
            return seconds <= Duration.ofHours(6).toNanos() ? RAW : seconds <= Duration.ofHours(72).toNanos() ? MINUTE
                    : seconds <= Duration.ofHours(720).toNanos() ? HOUR : DAY;
        }

        /** The rollups keep the states of the aggregates, except for the last value, which only the raw points have. */
        String aggregate(String aggregation) {
            if (this == RAW) {
                return switch (aggregation) {
                    case "min" -> "min(value)";
                    case "max" -> "max(value)";
                    case "sum" -> "sum(value)";
                    case "count" -> "toFloat64(count())";
                    case "last" -> "argMax(value, recorded_at)";
                    default -> "avg(value)";
                };
            }
            return switch (aggregation) {
                case "min" -> "minMerge(min_val)";
                case "max" -> "maxMerge(max_val)";
                case "sum" -> "sumMerge(sum_val)";
                case "count" -> "toFloat64(countMerge(count_val))";
                default -> "sumMerge(sum_val) / countMerge(count_val)";
            };
        }
    }

    private static Sql named(Window window, String metric) {
        return Sql.within(window).add(" AND name = ?", metric);
    }

    private static String bucket(int minutes) {
        return ClickHouseConditions.bucket(minutes);
    }

    @Override
    public double average(Window window, String metric) {
        Table table = Table.of(window);
        // Without points the average is NaN, not NULL.
        return clickHouseSql.first(Sql.of("SELECT ifNotFinite(" + table.aggregate("avg") + ", 0) AS average FROM " + table.table
                + " WHERE ").add(named(window, metric)), row -> row.decimal("average"));
    }

    @Override
    public List<String> servers(Window window) {
        return clickHouseSql.list(Sql.of("SELECT DISTINCT tags['server_name'] AS server FROM metric_points WHERE ")
                .add(Sql.within(window)).add(HAS_SERVER + " ORDER BY server ASC"), row -> row.text("server"));
    }

    @Override
    public List<ServerSample> latestPerServer(UUID projectId, String metric, Instant since) {
        return clickHouseSql.list(Sql.of("""
                SELECT tags['server_name'] AS server, argMax(value, recorded_at) AS latest, max(recorded_at) AS reported_at,
                    argMax(tags, recorded_at) AS latest_tags
                FROM metric_points WHERE project_id = ? AND name = ? AND recorded_at >= ?""" + HAS_SERVER
                + " GROUP BY server ORDER BY server ASC", projectId, metric, since),
                row -> new ServerSample(row.text("server"), row.decimal("latest"), row.time("reported_at"), row.map("latest_tags")));
    }

    @Override
    public Map<String, List<TimePoint>> averagePerServer(Window window, String metric, int intervalMinutes,
                                                         Collection<String> servers) {
        Table table = Table.of(window);
        Sql query = Sql.of("SELECT " + bucket(intervalMinutes) + ", tags['server_name'] AS server, " + table.aggregate("avg")
                + " AS average FROM " + table.table + " WHERE ").add(named(window, metric));
        if (servers.isEmpty()) {
            query.add(HAS_SERVER);
        } else {
            query.add(" AND tags['server_name'] IN (?)", servers);
        }
        return clickHouseSql.read(query.add(" GROUP BY bucket, server ORDER BY bucket ASC, server ASC"), rows -> {
            Map<String, List<TimePoint>> points = new LinkedHashMap<>();
            while (rows.next()) {
                points.computeIfAbsent(rows.text("server"), server -> new ArrayList<>())
                        .add(new TimePoint(rows.time("bucket"), rows.decimal("average")));
            }
            return points;
        });
    }

    /** A tag a sample lacks reads as an empty one, so none is left out. */
    @Override
    public Map<List<String>, List<TimePoint>> series(Series series) {
        Table table = series.aggregation() == Aggregation.LAST ? Table.RAW : Table.of(series.window());
        Sql query = Sql.of("SELECT " + bucket(series.intervalMinutes()) + ", " + table.aggregate(switch (series.aggregation()) {
            case AVERAGE -> "avg";
            case LARGEST -> "max";
            case LAST -> "last";
        }) + " AS result");
        StringBuilder groups = new StringBuilder();
        for (int i = 0; i < series.groupBy().size(); i++) {
            query.add(", tags[?] AS group_" + i, series.groupBy().get(i));
            groups.append(", group_").append(i);
        }
        query.add(" FROM " + table.table + " WHERE ").add(named(series.window(), series.metric())).add(tagged(series.tags()));
        return clickHouseSql.read(query.add(" GROUP BY bucket" + groups + " ORDER BY bucket ASC"), rows -> {
            Map<List<String>, List<TimePoint>> points = new LinkedHashMap<>();
            while (rows.next()) {
                List<String> key = new ArrayList<>(series.groupBy().size());
                for (int i = 0; i < series.groupBy().size(); i++) {
                    key.add(rows.text("group_" + i));
                }
                points.computeIfAbsent(key, group -> new ArrayList<>())
                        .add(new TimePoint(rows.time("bucket"), rows.decimal("result")));
            }
            return points;
        });
    }

    private static Sql tagged(Map<String, String> tags) {
        Sql sql = Sql.of("");
        new TreeMap<>(tags).forEach((key, value) -> sql.add(" AND tags[?] = ?", key, value));
        return sql;
    }

    @Override
    public Groups query(Query q) {
        boolean grouped = !q.groupBy().isEmpty();
        boolean rate = q.aggregation().equals("rate");
        Table table = q.aggregation().equals("last") ? Table.RAW : Table.of(q.window());
        int interval = q.intervalMinutes();
        if (rate) {
            // A day of a counter is one sample, too few to difference, and no bucket can be finer than the samples.
            table = table == Table.DAY ? Table.HOUR : table;
            interval = Math.max(interval, table.stepMinutes);
        }
        Sql sql = Sql.of("SELECT " + bucket(interval));
        for (int i = 0; i < q.groupBy().size(); i++) {
            sql.add(i == 0 ? ", " : " || '" + MetricGroups.SEPARATOR + "' || ").add("tags[?]", q.groupBy().get(i));
        }
        sql.addIf(grouped, " AS group_key");
        if (rate) {
            sql.add(", sum(greatest(delta, 0)) / ? AS result FROM (", interval * 60.0).add(increases(q, table))
                    .add(") WHERE position > 1 AND recorded_at >= ?", q.window().from());
        } else {
            sql.add(", " + table.aggregate(q.aggregation()) + " AS result FROM " + table.table + " WHERE ")
                    .add(named(q.window(), q.name())).add(tagged(q.tagFilters()));
        }
        sql.add(" GROUP BY bucket").add(grouped ? ", group_key ORDER BY group_key ASC, bucket ASC" : " ORDER BY bucket ASC");
        // One group more than asked for, so that a cut is noticed.
        sql.addIf(grouped && q.maxGroups() > 0, " LIMIT ?", (q.maxGroups() + 1) * MAX_BUCKETS);
        return clickHouseSql.read(sql, rows -> {
            Map<String, List<TimePoint>> groups = new TreeMap<>();
            while (rows.next()) {
                String stored = grouped ? rows.text("group_key") : MetricGroups.ALL;
                String key = stored.isEmpty() ? MetricGroups.EMPTY : stored;
                List<TimePoint> points = groups.get(key);
                if (points == null) {
                    if (q.maxGroups() > 0 && groups.size() >= q.maxGroups()) {
                        return new Groups(groups, true);
                    }
                    groups.put(key, points = new ArrayList<>());
                }
                points.add(new TimePoint(rows.time("bucket"), rows.decimal("result")));
            }
            return new Groups(groups, false);
        });
    }

    /**
     * What every series grew by since its sample before. A series is its tags in order: rows from before they were written that
     * way hold one series under several orders, which the window would difference against each other. A counter only grows, so
     * the largest value of a rollup bucket is its last sample.
     */
    private static Sql increases(Query q, Table table) {
        Window w = q.window();
        Window lookback = new Window(w.projectId(), w.from().minus(RATE_LOOKBACK).minus(Duration.ofMinutes(table.stepMinutes)), w.to());
        Sql matching = named(lookback, q.name()).add(tagged(q.tagFilters()));
        return Sql.of("SELECT recorded_at, series AS tags, value - lagInFrame(value) OVER w AS delta, row_number() OVER w AS position"
                + " FROM (SELECT recorded_at, mapSort(points.tags) AS series, "
                + (table == Table.RAW ? "value" : "maxMerge(max_val) AS value") + " FROM " + table.table + " AS points WHERE ")
                .add(matching).addIf(table != Table.RAW, " GROUP BY recorded_at, series")
                .add(") WINDOW w AS (PARTITION BY series ORDER BY recorded_at ROWS BETWEEN UNBOUNDED PRECEDING AND CURRENT ROW)");
    }

    @Override
    public List<DiscoveredMetric> discover(Window window) {
        return clickHouseSql.list(Sql.of("SELECT name, groupUniqArrayArray(mapKeys(tags)) AS tag_keys FROM metric_points WHERE ")
                .add(Sql.within(window)).add(" GROUP BY name ORDER BY name ASC"),
                row -> new DiscoveredMetric(row.text("name"), row.texts("tag_keys"), "", ""));
    }

    @Override
    public List<String> tagValues(Window window, String metric, String tagKey) {
        return clickHouseSql.list(Sql.of("SELECT DISTINCT tags[?] AS tag_value FROM metric_points WHERE ", tagKey)
                .add(named(window, metric)).add(" AND tags[?] != '' ORDER BY tag_value ASC", tagKey), row -> row.text("tag_value"));
    }
}
