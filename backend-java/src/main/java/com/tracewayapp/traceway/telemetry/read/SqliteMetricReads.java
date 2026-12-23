package com.tracewayapp.traceway.telemetry.read;

import com.tracewayapp.traceway.db.Database;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.UUID;

public final class SqliteMetricReads implements MetricReads {
    /** How far before the range a rate looks for the sample its first increase is counted from. */
    private static final Duration RATE_LOOKBACK = Duration.ofMinutes(10);
    private static final String SERVER = "json_extract(tags, '$.server_name')";
    private static final String HAS_SERVER = " AND " + SERVER + " IS NOT NULL AND " + SERVER + " != ''";

    /** A tag's value; the key is a parameter. */
    static final String TAG = "json_extract(tags, '$.\"' || ? || '\"')";

    @Override
    public Series query(Query q) {
        boolean grouped = !q.groupBy().isEmpty();
        Sql sql = Sql.of("SELECT " + TimePoint.bucket(q.intervalMinutes()) + " AS bucket, ");
        for (int i = 0; i < q.groupBy().size(); i++) {
            sql.addIf(i > 0, " || ? || ", MetricGroups.SEPARATOR).add(TAG, q.groupBy().get(i));
        }
        sql.addIf(grouped, " AS group_key, ").add(aggregate(q)).add(" FROM ").add(rows(q));
        for (Map.Entry<String, String> filter : new TreeMap<>(q.tagFilters()).entrySet()) {
            sql.add(" AND " + TAG + " = ?", filter.getKey(), filter.getValue());
        }
        sql.add(" GROUP BY bucket").add(grouped ? ", group_key ORDER BY group_key ASC, bucket ASC" : " ORDER BY bucket ASC");
        // One group more than asked for, so that a cut is noticed.
        sql.addIf(grouped && q.maxGroups() > 0, " LIMIT ?", (q.maxGroups() + 1) * MAX_BUCKETS);
        return sql.read(rows -> {
            Row row = new Row(rows);
            Map<String, List<TimePoint>> groups = new TreeMap<>();
            while (rows.next()) {
                String key = grouped ? groupKey(row.textOrNull("group_key")) : MetricGroups.ALL;
                List<TimePoint> points = groups.get(key);
                if (points == null) {
                    if (q.maxGroups() > 0 && groups.size() >= q.maxGroups()) {
                        return new Series(groups, true);
                    }
                    groups.put(key, points = new ArrayList<>());
                }
                points.add(new TimePoint(TimePoint.bucketTime(row), row.decimal("agg_value")));
            }
            return new Series(groups, false);
        });
    }

    /** Rows without the tag count for the whole metric. */
    private static String groupKey(String stored) {
        return stored == null ? MetricGroups.ALL : stored.isEmpty() ? MetricGroups.EMPTY : stored;
    }

    private static Sql aggregate(Query q) {
        return switch (q.aggregation()) {
            case "rate" -> Sql.of("sum(CASE WHEN delta > 0 THEN delta ELSE 0 END) / ? AS agg_value", q.intervalMinutes() * 60.0);
            case "min" -> Sql.of("min(value) AS agg_value");
            case "max" -> Sql.of("max(value) AS agg_value");
            case "sum" -> Sql.of("sum(value) AS agg_value");
            case "count" -> Sql.of("CAST(COUNT(*) AS REAL) AS agg_value");
            // SQLite takes a bare column from the row that holds the group's max().
            case "last" -> Sql.of("value AS agg_value, max(recorded_at) AS last_ts");
            default -> Sql.of("avg(value) AS agg_value");
        };
    }

    private static Sql rows(Query q) {
        Window w = q.window();
        if (!q.aggregation().equals("rate")) {
            return named(w, q.name());
        }
        Window lookback = new Window(w.projectId(), w.from().minus(RATE_LOOKBACK), w.to());
        return Sql.of("(SELECT recorded_at, tags, value - lag(value) OVER (PARTITION BY tags ORDER BY recorded_at) AS delta FROM ")
                .add(named(lookback, q.name())).add(") WHERE recorded_at >= ? AND delta IS NOT NULL", w.from());
    }

    private static Sql named(Window window, String metricName) {
        return Sql.of("metric_points WHERE ").add(window.where()).add(" AND name = ?", metricName);
    }

    @Override
    public List<DiscoveredMetric> discover(Window window) {
        Map<String, List<String>> tagKeys = new LinkedHashMap<>();
        Sql.of("SELECT name, j.key AS tag_key FROM metric_points LEFT JOIN json_each(tags) j WHERE ").add(window.where())
                .add(" GROUP BY name, j.key ORDER BY name ASC, j.key ASC")
                .list(row -> {
                    List<String> keys = tagKeys.computeIfAbsent(row.text("name"), n -> new ArrayList<>());
                    String key = row.text("tag_key");
                    return !key.isEmpty() && keys.add(key);
                });
        return tagKeys.entrySet().stream().map(e -> new DiscoveredMetric(e.getKey(), e.getValue(), "", "")).toList();
    }

    @Override
    public List<String> tagValues(Window window, String metricName, String tagKey) {
        return Sql.of("SELECT DISTINCT " + TAG + " AS tag_value FROM ", tagKey).add(named(window, metricName))
                .add(" AND " + TAG + " IS NOT NULL AND " + TAG + " != '' ORDER BY tag_value ASC", tagKey, tagKey)
                .list(row -> row.text("tag_value"));
    }

    @Override
    public List<String> servers(Window window) {
        return Sql.of("SELECT DISTINCT " + SERVER + " AS sn FROM metric_points WHERE ").add(window.where())
                .add(HAS_SERVER + " ORDER BY sn ASC").list(row -> row.text("sn"));
    }

    @Override
    public double average(Window window, String metricName) {
        Double average = Sql.of("SELECT COALESCE(avg(value), 0) AS average FROM ").add(named(window, metricName))
                .first(row -> row.decimal("average"));
        return average == null ? 0 : average;
    }

    @Override
    public Map<String, List<TimePoint>> averagePerServer(Window window, String metricName, int intervalMinutes,
                                                         List<String> servers) {
        Sql sql = Sql.of("SELECT " + TimePoint.bucket(intervalMinutes) + " AS bucket, " + SERVER + " AS sn, avg(value) AS average FROM ")
                .add(named(window, metricName));
        if (servers.isEmpty()) {
            sql.add(HAS_SERVER);
        } else {
            sql.add(" AND " + SERVER + " IN ").addIn(servers);
        }
        Map<String, List<TimePoint>> series = new TreeMap<>();
        sql.add(" GROUP BY bucket, sn ORDER BY bucket ASC, sn ASC").list(row -> series
                .computeIfAbsent(row.text("sn"), s -> new ArrayList<>())
                .add(new TimePoint(TimePoint.bucketTime(row), row.decimal("average"))));
        return series;
    }

    @Override
    public List<LatestPoint> latestPerServer(UUID projectId, String metricName, Instant since) {
        return Sql.of("SELECT sn, value, recorded_at, tags FROM (SELECT " + SERVER + " AS sn, value, recorded_at, tags, "
                        + "ROW_NUMBER() OVER (PARTITION BY " + SERVER + " ORDER BY recorded_at DESC) AS row_number "
                        + "FROM metric_points WHERE project_id = ? AND name = ? AND recorded_at >= ?" + HAS_SERVER
                        + ") WHERE row_number = 1 ORDER BY sn ASC", projectId, metricName, since)
                .list(SqliteMetricReads::latest);
    }

    private static LatestPoint latest(Row row) throws SQLException {
        Map<String, String> tags = Database.stringMap(row.text("tags"));
        return new LatestPoint(row.text("sn"), row.decimal("value"), row.time("recorded_at"), tags == null ? Map.of() : tags);
    }
}
