package com.tracewayapp.traceway.telemetry.read;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

public final class SqliteMetricReads implements MetricReads {
    private static final String SERVER = "json_extract(tags, '$.server_name')";
    private static final String HAS_SERVER = " AND " + SERVER + " IS NOT NULL AND " + SERVER + " != ''";
    private static final String TAG = "json_extract(tags, '$.\"' || ? || '\"')";

    @Override
    public double average(Window window, String metric) {
        return Sql.of("SELECT COALESCE(avg(value), 0) AS value FROM metric_points WHERE ").add(window.where())
                .add(" AND name = ?", metric).first(row -> row.decimal("value"));
    }

    @Override
    public List<String> servers(Window window) {
        return Sql.of("SELECT DISTINCT " + SERVER + " AS server FROM metric_points WHERE ").add(window.where())
                .add(HAS_SERVER + " ORDER BY server ASC").list(row -> row.text("server"));
    }

    @Override
    public List<ServerSample> latestPerServer(UUID projectId, String metric, Instant since) {
        return Sql.of("SELECT server, value, recorded_at, tags FROM (SELECT " + SERVER + " AS server, value, recorded_at, tags,"
                + " ROW_NUMBER() OVER (PARTITION BY " + SERVER + " ORDER BY recorded_at DESC) AS position FROM metric_points"
                + " WHERE project_id = ? AND name = ? AND recorded_at >= ?" + HAS_SERVER + ") WHERE position = 1 ORDER BY server ASC",
                projectId, metric, since)
                .list(row -> new ServerSample(row.text("server"), row.decimal("value"), row.time("recorded_at"), row.map("tags")));
    }

    @Override
    public Map<String, List<TimePoint>> averagePerServer(Window window, String metric, int intervalMinutes,
                                                         Collection<String> servers) {
        Sql query = Sql.of("SELECT " + TimePoint.bucket(intervalMinutes) + " AS bucket, " + SERVER + " AS server, avg(value) AS value"
                + " FROM metric_points WHERE ").add(window.where()).add(" AND name = ?", metric);
        if (servers.isEmpty()) {
            query.add(HAS_SERVER);
        } else {
            query.add(" AND " + SERVER + " IN ").addIn(servers);
        }
        return query.add(" GROUP BY bucket, server ORDER BY bucket ASC, server ASC").read(rows -> {
            Row row = new Row(rows);
            Map<String, List<TimePoint>> points = new LinkedHashMap<>();
            while (rows.next()) {
                points.computeIfAbsent(row.text("server"), server -> new ArrayList<>())
                        .add(new TimePoint(TimePoint.bucketTime(row), row.decimal("value")));
            }
            return points;
        });
    }

    @Override
    public Map<List<String>, List<TimePoint>> series(Series series) {
        int groups = series.groupBy().size();
        Sql query = Sql.of("SELECT " + TimePoint.bucket(series.intervalMinutes()) + " AS bucket, " + switch (series.aggregation()) {
            case AVERAGE -> "avg(value) AS value";
            case LARGEST -> "max(value) AS value";
            // SQLite takes a bare column from the row that holds the maximum.
            case LAST -> "value, max(recorded_at)";
        });
        StringBuilder columns = new StringBuilder();
        for (int i = 0; i < groups; i++) {
            query.add(", " + TAG + " AS group_" + i, series.groupBy().get(i));
            columns.append(", group_").append(i);
        }
        query.add(" FROM metric_points WHERE ").add(series.window().where()).add(" AND name = ?", series.metric());
        series.tags().forEach((key, value) -> query.add(" AND " + TAG + " = ?", key, value));
        return query.add(" GROUP BY bucket" + columns + " ORDER BY bucket ASC").read(rows -> {
            Row row = new Row(rows);
            Map<List<String>, List<TimePoint>> points = new LinkedHashMap<>();
            while (rows.next()) {
                List<String> key = new ArrayList<>(groups);
                for (int i = 0; i < groups && !row.isNull("group_" + i); i++) {
                    key.add(row.text("group_" + i));
                }
                if (key.size() == groups) {
                    points.computeIfAbsent(key, group -> new ArrayList<>())
                            .add(new TimePoint(TimePoint.bucketTime(row), row.decimal("value")));
                }
            }
            return points;
        });
    }
}
