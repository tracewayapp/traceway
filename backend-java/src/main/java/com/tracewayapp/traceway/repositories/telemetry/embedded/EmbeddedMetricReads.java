package com.tracewayapp.traceway.repositories.telemetry.embedded;

import com.tracewayapp.traceway.config.EmbeddedStorage;
import com.tracewayapp.traceway.models.telemetry.DiscoveredMetric;
import com.tracewayapp.traceway.models.telemetry.TimePoint;
import com.tracewayapp.traceway.models.telemetry.search.Window;
import com.tracewayapp.traceway.repositories.telemetry.MetricGroups;
import com.tracewayapp.traceway.repositories.telemetry.MetricReads;
import com.tracewayapp.traceway.repositories.telemetry.Row;
import com.tracewayapp.traceway.repositories.telemetry.Sql;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;
import org.springframework.stereotype.Repository;

@Repository
@EmbeddedStorage
public class EmbeddedMetricReads implements MetricReads {
    /** How far before the range a rate looks for the sample its first increase is counted from. */
    private static final Duration RATE_LOOKBACK = Duration.ofMinutes(10);
    /** What depends on the order of the samples and not only on their values. */
    private static final Set<String> NEEDS_NEIGHBOURS = Set.of("rate", "last");

    private final EmbeddedSql embeddedSql;
    private final EmbeddedDialect dialect;
    private final String server;
    private final String hasServer;
    /** A tag's value; the key is a parameter. */
    private final String tag;

    public EmbeddedMetricReads(EmbeddedSql embeddedSql, EmbeddedDialect dialect) {
        this.embeddedSql = embeddedSql;
        this.dialect = dialect;
        server = dialect.serverName();
        hasServer = " AND " + server + " IS NOT NULL AND " + server + " != ''";
        tag = dialect.entry("tags");
    }

    private String bucket(int intervalMinutes) {
        return dialect.bucket("recorded_at", intervalMinutes * 60L) + " AS bucket";
    }

    @Override
    public double average(Window window, String metric) {
        return embeddedSql.first(Sql.of("SELECT COALESCE(avg(value), 0) AS value FROM metric_points WHERE ").add(Sql.within(window))
                .add(" AND name = ?", metric), row -> row.decimal("value"));
    }

    @Override
    public List<String> servers(Window window) {
        return embeddedSql.list(Sql.of("SELECT DISTINCT " + server + " AS server FROM metric_points WHERE ").add(Sql.within(window))
                .add(hasServer + " ORDER BY server ASC"), row -> row.text("server"));
    }

    @Override
    public List<ServerSample> latestPerServer(UUID projectId, String metric, Instant since) {
        return embeddedSql.list(Sql.of("SELECT server, value, recorded_at, tags FROM (SELECT " + server + " AS server, value, recorded_at, tags,"
                + " ROW_NUMBER() OVER (PARTITION BY " + server + " ORDER BY recorded_at DESC) AS position FROM metric_points"
                + " WHERE project_id = ? AND name = ? AND recorded_at >= ?" + hasServer + ") AS samples WHERE position = 1 ORDER BY server ASC",
                projectId, metric, since), row -> new ServerSample(row.text("server"), row.decimal("value"), row
                .time("recorded_at"), row.map("tags")));
    }

    @Override
    public Map<String, List<TimePoint>> averagePerServer(Window window, String metric, int intervalMinutes,
                                                         Collection<String> servers) {
        Sql query = Sql.of("SELECT " + bucket(intervalMinutes) + ", " + server + " AS server, avg(value) AS value"
                + " FROM metric_points WHERE ").add(Sql.within(window)).add(" AND name = ?", metric);
        if (servers.isEmpty()) {
            query.add(hasServer);
        } else {
            query.add(" AND " + server + " IN ").addIn(servers);
        }
        return embeddedSql.read(query.add(" GROUP BY bucket, server ORDER BY bucket ASC, server ASC"), rows -> {
            Row row = new Row(rows);
            Map<String, List<TimePoint>> points = new LinkedHashMap<>();
            while (rows.next()) {
                points.computeIfAbsent(row.text("server"), server -> new ArrayList<>())
                        .add(new TimePoint(EmbeddedDialect.bucketTime(row), row.decimal("value")));
            }
            return points;
        });
    }

    @Override
    public Map<List<String>, List<TimePoint>> series(Series series) {
        int groups = series.groupBy().size();
        Sql query = Sql.of("SELECT " + bucket(series.intervalMinutes()) + ", " + switch (series.aggregation()) {
            case AVERAGE -> "avg(value) AS value";
            case LARGEST -> "max(value) AS value";
            case LAST -> dialect.latest("value", "recorded_at", "value");
        });
        StringBuilder columns = new StringBuilder();
        for (int i = 0; i < groups; i++) {
            query.add(", " + tag + " AS group_" + i, series.groupBy().get(i));
            columns.append(", group_").append(i);
        }
        query.add(" FROM metric_points WHERE ").add(Sql.within(series.window())).add(" AND name = ?", series.metric());
        series.tags().forEach((key, value) -> query.add(" AND " + tag + " = ?", key, value));
        return embeddedSql.read(query.add(" GROUP BY bucket" + columns + " ORDER BY bucket ASC"), rows -> {
            Row row = new Row(rows);
            Map<List<String>, List<TimePoint>> points = new LinkedHashMap<>();
            while (rows.next()) {
                List<String> key = new ArrayList<>(groups);
                for (int i = 0; i < groups && !row.isNull("group_" + i); i++) {
                    key.add(row.text("group_" + i));
                }
                if (key.size() == groups) {
                    points.computeIfAbsent(key, group -> new ArrayList<>())
                            .add(new TimePoint(EmbeddedDialect.bucketTime(row), row.decimal("value")));
                }
            }
            return points;
        });
    }

    @Override
    public Groups query(Query q) {
        boolean grouped = !q.groupBy().isEmpty();
        Sql filter = Sql.of("");
        for (Map.Entry<String, String> tags : new TreeMap<>(q.tagFilters()).entrySet()) {
            filter.add(" AND " + tag + " = ?", tags.getKey(), tags.getValue());
        }
        Sql sql = grouped || NEEDS_NEIGHBOURS.contains(q.aggregation()) ? groups(q, filter)
                : dialect.perBucket(aggregate(q.aggregation()), Sql.of("metric_points WHERE project_id = ? AND name = ?",
                        q.window().projectId(), q.name()), filter, q.window(), q.intervalMinutes() * 60L);
        return embeddedSql.read(sql, rows -> {
            Row row = new Row(rows);
            Map<String, List<TimePoint>> groups = new TreeMap<>();
            while (rows.next()) {
                if (row.isNull("agg_value")) {
                    continue;
                }
                String key = grouped ? groupKey(row.textOrNull("group_key")) : MetricGroups.ALL;
                List<TimePoint> points = groups.get(key);
                if (points == null) {
                    if (q.maxGroups() > 0 && groups.size() >= q.maxGroups()) {
                        return new Groups(groups, true);
                    }
                    groups.put(key, points = new ArrayList<>());
                }
                points.add(new TimePoint(EmbeddedDialect.bucketTime(row), row.decimal("agg_value")));
            }
            return new Groups(groups, false);
        });
    }

    /** Rows without the tag count for the whole metric. */
    private static String groupKey(String stored) {
        return stored == null ? MetricGroups.ALL : stored.isEmpty() ? MetricGroups.EMPTY : stored;
    }

    private Sql groups(Query q, Sql filter) {
        boolean grouped = !q.groupBy().isEmpty();
        Sql sql = Sql.of("SELECT " + bucket(q.intervalMinutes()) + ", ");
        for (int i = 0; i < q.groupBy().size(); i++) {
            sql.addIf(i > 0, " || ? || ", MetricGroups.SEPARATOR).add(tag, q.groupBy().get(i));
        }
        sql.addIf(grouped, " AS group_key, ");
        switch (q.aggregation()) {
            case "rate" -> sql.add("sum(CASE WHEN delta > 0 THEN delta ELSE 0 END) / ? AS agg_value", q.intervalMinutes() * 60.0);
            case "last" -> sql.add(dialect.latest("value", "recorded_at", "agg_value"));
            default -> sql.add(aggregate(q.aggregation()) + " AS agg_value");
        }
        sql.add(" FROM ").add(rows(q)).add(filter).add(" GROUP BY bucket")
                .add(grouped ? ", group_key ORDER BY group_key ASC, bucket ASC" : " ORDER BY bucket ASC");
        // One group more than asked for, so that a cut is noticed.
        return sql.addIf(grouped && q.maxGroups() > 0, " LIMIT ?", (q.maxGroups() + 1) * MAX_BUCKETS);
    }

    private static String aggregate(String aggregation) {
        return switch (aggregation) {
            case "min" -> "min(value)";
            case "max" -> "max(value)";
            case "sum" -> "sum(value)";
            case "count" -> "CAST(NULLIF(COUNT(*), 0) AS DOUBLE)";
            default -> "avg(value)";
        };
    }

    private static Sql rows(Query q) {
        Window w = q.window();
        if (!q.aggregation().equals("rate")) {
            return named(w, q.name());
        }
        Window lookback = new Window(w.projectId(), w.from().minus(RATE_LOOKBACK), w.to());
        return Sql.of("(SELECT recorded_at, tags, value - lag(value) OVER (PARTITION BY tags ORDER BY recorded_at) AS delta FROM ")
                .add(named(lookback, q.name())).add(") AS deltas WHERE recorded_at >= ? AND delta IS NOT NULL", w.from());
    }

    private static Sql named(Window window, String metricName) {
        return Sql.of("metric_points WHERE ").add(Sql.within(window)).add(" AND name = ?", metricName);
    }

    @Override
    public List<DiscoveredMetric> discover(Window window) {
        Map<String, List<String>> tagKeys = new LinkedHashMap<>();
        embeddedSql.list(Sql.of("SELECT name, j.key AS tag_key FROM metric_points" + dialect.joinKeys("tags", "j") + " WHERE ")
                .add(Sql.within(window))
                .add(" GROUP BY name, j.key ORDER BY name ASC, j.key ASC"), row -> {
                    List<String> keys = tagKeys.computeIfAbsent(row.text("name"), n -> new ArrayList<>());
                    String key = row.text("tag_key");
                    return !key.isEmpty() && keys.add(key);
                });
        return tagKeys.entrySet().stream().map(e -> new DiscoveredMetric(e.getKey(), e.getValue(), "", "")).toList();
    }

    @Override
    public List<String> tagValues(Window window, String metricName, String tagKey) {
        return embeddedSql.list(Sql.of("SELECT DISTINCT " + tag + " AS tag_value FROM ", tagKey).add(named(window, metricName))
                .add(" AND " + tag + " IS NOT NULL AND " + tag + " != '' ORDER BY tag_value ASC", tagKey, tagKey), row -> row
                .text("tag_value"));
    }
}
