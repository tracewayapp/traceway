package com.tracewayapp.traceway.queries.promquery;

import com.fasterxml.jackson.core.type.TypeReference;
import com.tracewayapp.traceway.db.Database;
import com.tracewayapp.traceway.db.SqlTimes;
import com.tracewayapp.traceway.json.GoJson;
import com.tracewayapp.traceway.queries.promql.engine.Interruption;
import com.tracewayapp.traceway.queries.promql.labels.Matcher;
import com.tracewayapp.traceway.queries.sql.SqlRead;
import com.tracewayapp.traceway.queries.sql.StoredTimes;
import com.tracewayapp.traceway.queries.sql.StoreException;
import com.tracewayapp.traceway.queries.text.GoStrings;
import com.tracewayapp.traceway.telemetry.histogram.Histogram;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.UUID;

/** Metrics of the SQLite telemetry store. Every point is kept until retention removes it, and coarser steps are computed. */
public final class SqliteMetricStore implements MetricStore {
    private static final TypeReference<TreeMap<String, String>> TAGS = new TypeReference<>() {};
    /** The group of rows the matchers leave out, told from others by identity. */
    private static final List<String> DROPPED = new ArrayList<>();

    private final Database database;

    public SqliteMetricStore(Database database) {
        this.database = database;
    }

    @Override
    public List<String> pointMetrics(UUID projectId, Instant from, Instant to, Interruption interruption) {
        List<String> names = new ArrayList<>();
        new SqlRead().add("SELECT DISTINCT name FROM metric_points WHERE project_id = ? AND recorded_at >= ? AND recorded_at <= ?"
                + " ORDER BY name", projectId.toString(), SqlTimes.fixedNano(from), SqlTimes.fixedNano(to))
            .run(database, interruption, row -> names.add(row.getString(1)));
        return names;
    }

    @Override
    public Resolution resolution(Instant oldest, Resolution wanted) {
        return wanted;
    }

    @Override
    public List<PointSeries> points(UUID projectId, PointRead read, Interruption interruption) {
        if (read.names().isEmpty()) {
            return List.of();
        }
        Map<Key, Samples> series = new LinkedHashMap<>();
        int[] samples = {0};
        boolean raw = read.resolution() == Resolution.RAW && !read.seriesOnly();
        select(projectId, read).run(database, interruption, row -> {
            if (!read.seriesOnly() && read.maxSamples() > 0 && ++samples[0] > read.maxSamples()) {
                throw new PointRead.TooManySamples();
            }
            String tags = row.getString(2);
            Key key = new Key(row.getString(1), tags == null ? "" : tags);
            Samples of = series.computeIfAbsent(key, k -> new Samples());
            if (!read.seriesOnly()) {
                long time = raw ? StoredTimes.epochMillis(row.getString(3)) : row.getLong(3) * 1000;
                of.add(time, read.value(key.name(), row.getDouble(4), row.getDouble(5), row.getDouble(6)));
            }
            return true;
        });
        List<PointSeries> result = new ArrayList<>(series.size());
        series.forEach((key, of) -> result.add(of.toSeries(key.name(), decodeTags(key.tags()))));
        return result;
    }

    private static SqlRead select(UUID projectId, PointRead read) {
        int step = read.resolution().seconds();
        SqlRead query = new SqlRead();
        if (read.seriesOnly()) {
            query.add("SELECT name, tags, 0, 0.0, 0.0, 0.0");
        } else if (step == 0) {
            query.add("SELECT name, tags, recorded_at, value, value, value");
        } else {
            // strftime rounds fractions to milliseconds first, which would put 12:00:59.9999 in the 12:01 bucket, so the
            // whole seconds are cut out.
            query.add("SELECT name, tags, (CAST(strftime('%s', substr(recorded_at, 1, 19)) AS INTEGER) / " + step + ") * " + step
                + " AS bucket, avg(value), min(value), max(value)");
        }
        query.add(" FROM metric_points WHERE project_id = ? AND name IN (", projectId.toString()).list(read.names())
            .add(") AND recorded_at >= ? AND recorded_at <= ?", SqlTimes.fixedNano(read.from()), SqlTimes.fixedNano(read.to()));
        for (PointRead.TagFilter filter : read.filters()) {
            query.add(" AND EXISTS (SELECT 1 FROM json_each(metric_points.tags) AS j WHERE j.key "
                + (filter.isExact() ? "=" : "GLOB") + " ? AND j.value = ?)",
                filter.isExact() ? filter.key() : filter.glob(), filter.value());
        }
        if (read.seriesOnly()) {
            query.add(" GROUP BY name, tags");
        } else if (step > 0) {
            query.add(" GROUP BY name, tags, bucket");
        }
        if (read.maxSamples() > 0) {
            query.add(" LIMIT " + (read.maxSamples() + 1L));
        }
        return query;
    }

    private record Key(String name, String tags) {}

    private static final class Samples {
        private long[] times = new long[16];
        private double[] values = new double[16];
        private int size;
        private boolean sorted = true;

        void add(long time, double value) {
            if (size == times.length) {
                times = Arrays.copyOf(times, size * 2);
                values = Arrays.copyOf(values, size * 2);
            }
            sorted &= size == 0 || times[size - 1] <= time;
            times[size] = time;
            values[size++] = value;
        }

        PointSeries toSeries(String name, Map<String, String> tags) {
            long[] t = Arrays.copyOf(times, size);
            double[] v = Arrays.copyOf(values, size);
            if (!sorted) {
                Integer[] order = new Integer[size];
                Arrays.setAll(order, i -> i);
                Arrays.sort(order, Comparator.comparingLong(i -> times[i]));
                for (int i = 0; i < size; i++) {
                    t[i] = times[order[i]];
                    v[i] = values[order[i]];
                }
            }
            return new PointSeries(name, tags, t, v);
        }
    }

    private static Map<String, String> decodeTags(String json) {
        if (json.isEmpty() || json.equals("null")) {
            return Map.of();
        }
        try {
            return GoJson.decode(json.getBytes(StandardCharsets.UTF_8), TAGS);
        } catch (IOException e) {
            throw new StoreException(new IOException("metric tags " + GoStrings.quote(json) + ": " + e.getMessage(), e));
        }
    }

    @Override
    public List<HistogramMetric> histogramMetrics(UUID projectId, Instant from, Instant to, Interruption interruption) {
        Map<String, Set<String>> keys = new TreeMap<>(GoStrings::compare);
        new SqlRead().add("SELECT DISTINCT name, dims FROM metric_histograms WHERE project_id = ? AND recorded_at >= ?"
                + " AND recorded_at <= ?", projectId.toString(), SqlTimes.fixedNano(from), SqlTimes.fixedNano(to))
            .run(database, interruption, row -> {
                keys.computeIfAbsent(row.getString(1), n -> new TreeSet<>(GoStrings::compare)).addAll(decodeDims(row.getString(2)).keySet());
                return true;
            });
        List<HistogramMetric> metrics = new ArrayList<>(keys.size());
        keys.forEach((name, tagKeys) -> metrics.add(new HistogramMetric(name, List.copyOf(tagKeys))));
        return metrics;
    }

    /** Unlike the tags of points, dimensions that cannot be read count as none. */
    private static Map<String, String> decodeDims(String json) {
        if (json == null || json.isEmpty()) {
            return Map.of();
        }
        try {
            Map<String, String> dims = GoJson.decode(json.getBytes(StandardCharsets.UTF_8), TAGS);
            return dims == null ? Map.of() : dims;
        } catch (IOException e) {
            return Map.of();
        }
    }

    /**
     * The first equality matcher of each key goes to SQL; the others are applied to each distinct set of dimensions once.
     */
    @Override
    public HistogramGroups histograms(UUID projectId, HistogramRead read, Interruption interruption) {
        SqlRead query = new SqlRead().add("SELECT grain_seconds, recorded_at, dims, cnt, total, min_val, max_val, zero_cnt, buckets,"
                + " CASE WHEN weight_squares > 0 THEN weight_squares ELSE cnt * 1000 END FROM metric_histograms WHERE project_id = ? AND name = ? AND recorded_at >= ? AND recorded_at <= ?",
            projectId.toString(), read.name(), SqlTimes.fixedNano(read.from()), SqlTimes.fixedNano(read.to()));
        List<Matcher> rest = new ArrayList<>();
        Set<String> pushed = new HashSet<>();
        for (Matcher matcher : read.matchers()) {
            if (matcher.type() != Matcher.Type.EQUAL || !pushed.add(matcher.name())) {
                rest.add(matcher);
            } else if (matcher.value().isEmpty()) {
                query.add(" AND COALESCE(json_extract(dims, '$.\"' || ? || '\"'), '') = ''", matcher.name());
            } else {
                query.add(" AND json_extract(dims, '$.\"' || ? || '\"') = ?", matcher.name(), matcher.value());
            }
        }
        HistogramCollector collector = new HistogramCollector(read.intervalMinutes(), read.groupBy(), read.maxGroups());
        Map<String, List<String>> groups = new HashMap<>();
        query.run(database, interruption, row -> {
            List<String> values = groups.computeIfAbsent(row.getString(3), dims -> groupOf(read, rest, decodeDims(dims)));
            if (values != DROPPED) {
                collector.add(Math.floorDiv(StoredTimes.epochNanos(row.getString(2)), 1_000_000_000L), values, histogram(row), row.getInt(1));
            }
            return true;
        });
        return collector.result();
    }

    private static List<String> groupOf(HistogramRead read, List<Matcher> matchers, Map<String, String> dims) {
        Map<String, String> tags = new HashMap<>();
        List<String> values = new ArrayList<>(read.groupBy().size());
        for (String key : read.groupBy()) {
            String value = dims.getOrDefault(key, "");
            values.add(value);
            tags.put(key, value);
        }
        boolean kept = matchers.stream().allMatch(m -> m.matches(dims.getOrDefault(m.name(), ""))) && read.keep().test(tags);
        return kept ? values : DROPPED;
    }

    private static Histogram histogram(ResultSet row) throws SQLException {
        try {
            return Histogram.restore(row.getDouble(4), row.getDouble(5), row.getDouble(6), row.getDouble(7), row.getDouble(8),
                row.getString(9), row.getDouble(10));
        } catch (IOException e) {
            throw new StoreException(new IOException("metric_histograms buckets: " + e.getMessage(), e));
        }
    }
}
