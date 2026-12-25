package com.tracewayapp.traceway.repositories.telemetry.embedded;

import com.tracewayapp.traceway.db.Database;
import com.tracewayapp.traceway.json.Json;
import com.tracewayapp.traceway.models.telemetry.histogram.Histogram;
import com.tracewayapp.traceway.query.promql.engine.Interruption;
import com.tracewayapp.traceway.query.promql.labels.Matcher;
import com.tracewayapp.traceway.query.promquery.HistogramCollector;
import com.tracewayapp.traceway.query.promquery.HistogramGroups;
import com.tracewayapp.traceway.query.promquery.HistogramMetric;
import com.tracewayapp.traceway.query.promquery.HistogramRead;
import com.tracewayapp.traceway.query.promquery.PointRead;
import com.tracewayapp.traceway.query.promquery.PointSeries;
import com.tracewayapp.traceway.query.promquery.Resolution;
import com.tracewayapp.traceway.query.text.ByteText;
import com.tracewayapp.traceway.repositories.telemetry.MetricStore;
import com.tracewayapp.traceway.repositories.telemetry.sql.SqlRead;
import com.tracewayapp.traceway.repositories.telemetry.sql.StoreException;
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
import tools.jackson.core.JacksonException;
import tools.jackson.core.type.TypeReference;

/** Metrics of an embedded telemetry store. Every point is kept until retention removes it, and coarser steps are computed. */
abstract sealed class EmbeddedMetricStore implements MetricStore permits SqliteMetricStore, DuckDbMetricStore {
    private static final TypeReference<TreeMap<String, String>> TAGS = new TypeReference<>() {};
    /** The group of rows the matchers leave out, told from others by identity. */
    private static final List<String> DROPPED = new ArrayList<>();

    private final Database database;

    EmbeddedMetricStore(Database database) {
        this.database = database;
    }

    /** {@code recorded_at} in the form {@link #millis} reads. */
    abstract String time();

    /** A {@link #time} column in Unix milliseconds. */
    abstract long millis(ResultSet row, int column) throws SQLException;

    /** The start of the bucket {@code recorded_at} is in, in Unix seconds. */
    abstract String bucket(int seconds);

    /** Whether an entry of {@code json_each(...) AS j} has the key and the value given as parameters. */
    abstract SqlRead matches(PointRead.TagFilter filter);

    /** The value of a dimension, whose name is a parameter. */
    abstract String dimension();

    @Override
    public List<String> pointMetrics(UUID projectId, Instant from, Instant to, Interruption interruption) {
        List<String> names = new ArrayList<>();
        new SqlRead().add("SELECT DISTINCT name FROM metric_points WHERE project_id = ? AND recorded_at >= ? AND recorded_at <= ?"
                + " ORDER BY name", projectId.toString(), from, to)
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
                long time = raw ? millis(row, 3) : row.getLong(3) * 1000;
                of.add(time, read.value(key.name(), row.getDouble(4), row.getDouble(5), row.getDouble(6)));
            }
            return true;
        });
        List<PointSeries> result = new ArrayList<>(series.size());
        series.forEach((key, of) -> result.add(of.toSeries(key.name(), decodeTags(key.tags()))));
        return result;
    }

    private SqlRead select(UUID projectId, PointRead read) {
        int step = read.resolution().seconds();
        SqlRead query = new SqlRead();
        if (read.seriesOnly()) {
            query.add("SELECT name, tags, 0, 0.0, 0.0, 0.0");
        } else if (step == 0) {
            query.add("SELECT name, tags, " + time() + ", value, value, value");
        } else {
            query.add("SELECT name, tags, " + bucket(step) + " AS bucket, avg(value), min(value), max(value)");
        }
        query.add(" FROM metric_points WHERE project_id = ? AND name IN (", projectId.toString()).list(read.names())
            .add(") AND recorded_at >= ? AND recorded_at <= ?", read.from(), read.to());
        for (PointRead.TagFilter filter : read.filters()) {
            query.add(" AND EXISTS (SELECT 1 FROM json_each(metric_points.tags) AS j WHERE ").add(matches(filter)).add(")");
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
            return Json.decode(json.getBytes(StandardCharsets.UTF_8), TAGS);
        } catch (JacksonException e) {
            throw new StoreException(new IOException("metric tags " + ByteText.quote(json) + ": " + e.getMessage(), e));
        }
    }

    @Override
    public List<HistogramMetric> histogramMetrics(UUID projectId, Instant from, Instant to, Interruption interruption) {
        Map<String, Set<String>> keys = new TreeMap<>(ByteText::compare);
        new SqlRead().add("SELECT DISTINCT name, dims FROM metric_histograms WHERE project_id = ? AND recorded_at >= ?"
                + " AND recorded_at <= ?", projectId.toString(), from, to)
            .run(database, interruption, row -> {
                keys.computeIfAbsent(row.getString(1), n -> new TreeSet<>(ByteText::compare)).addAll(decodeDims(row.getString(2)).keySet());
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
            Map<String, String> dims = Json.decode(json.getBytes(StandardCharsets.UTF_8), TAGS);
            return dims == null ? Map.of() : dims;
        } catch (JacksonException e) {
            return Map.of();
        }
    }

    /**
     * The first equality matcher of each key goes to SQL; the others are applied to each distinct set of dimensions once.
     */
    @Override
    public HistogramGroups histograms(UUID projectId, HistogramRead read, Interruption interruption) {
        SqlRead query = new SqlRead().add("SELECT grain_seconds, " + time() + ", dims, cnt, total, min_val, max_val, zero_cnt, buckets,"
                + " CASE WHEN weight_squares > 0 THEN weight_squares ELSE cnt * 1000 END FROM metric_histograms WHERE project_id = ? AND name = ? AND recorded_at >= ? AND recorded_at <= ?",
            projectId.toString(), read.name(), read.from(), read.to());
        List<Matcher> rest = new ArrayList<>();
        Set<String> pushed = new HashSet<>();
        for (Matcher matcher : read.matchers()) {
            if (matcher.type() != Matcher.Type.EQUAL || !pushed.add(matcher.name())) {
                rest.add(matcher);
            } else if (matcher.value().isEmpty()) {
                query.add(" AND COALESCE(" + dimension() + ", '') = ''", matcher.name());
            } else {
                query.add(" AND " + dimension() + " = ?", matcher.name(), matcher.value());
            }
        }
        HistogramCollector collector = new HistogramCollector(read.intervalMinutes(), read.groupBy(), read.maxGroups());
        Map<String, List<String>> groups = new HashMap<>();
        query.run(database, interruption, row -> {
            List<String> values = groups.computeIfAbsent(row.getString(3), dims -> groupOf(read, rest, decodeDims(dims)));
            if (values != DROPPED) {
                collector.add(Math.floorDiv(millis(row, 2), 1000L), values, histogram(row), row.getInt(1));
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
        } catch (JacksonException e) {
            throw new StoreException(new IOException("metric_histograms buckets: " + e.getMessage(), e));
        }
    }
}
