package com.tracewayapp.traceway.repositories.telemetry.embedded;

import com.tracewayapp.traceway.config.EmbeddedStorage;
import com.tracewayapp.traceway.db.Database;
import com.tracewayapp.traceway.models.telemetry.DiscoveredMetric;
import com.tracewayapp.traceway.models.telemetry.MetricExemplar;
import com.tracewayapp.traceway.models.telemetry.histogram.Histogram;
import com.tracewayapp.traceway.models.telemetry.histogram.HistogramSeries;
import com.tracewayapp.traceway.models.telemetry.search.Window;
import com.tracewayapp.traceway.repositories.telemetry.HistogramReads;
import com.tracewayapp.traceway.repositories.telemetry.MetricGroups;
import com.tracewayapp.traceway.repositories.telemetry.Row;
import com.tracewayapp.traceway.repositories.telemetry.Sql;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.TreeSet;
import org.springframework.stereotype.Repository;

/** The embedded stores keep dimensions and buckets as JSON, so rows are merged here and not in SQL. */
@Repository
@EmbeddedStorage
public class EmbeddedHistogramReads implements HistogramReads {
    private static final int MAX_EXEMPLARS = 50;
    /** Rows older than the weight column have no weights, so they are read as sampled at the largest weight. */
    private static final String SELECT = "SELECT grain_seconds, recorded_at, dims, cnt, total, min_val, max_val, zero_cnt, buckets, "
            + "CASE WHEN weight_squares > 0 THEN weight_squares ELSE cnt * 1000 END AS weight_squares FROM metric_histograms WHERE ";

    private final EmbeddedSql embeddedSql;
    /** The value of a dimension; the key is a parameter. */
    private final String dim;

    public EmbeddedHistogramReads(EmbeddedSql embeddedSql, EmbeddedDialect dialect) {
        this.embeddedSql = embeddedSql;
        dim = dialect.entry("dims");
    }

    @Override
    public HistogramSeries.Result query(Window window, String name, int intervalMinutes, Map<String, String> tagFilters,
                                        List<String> groupBy, int maxGroups) {
        HistogramSeries series = new HistogramSeries(intervalMinutes, maxGroups);
        Map<String, String> groups = new HashMap<>();
        embeddedSql.list(Sql.of(SELECT).add(named(window, name)).add(matching(tagFilters)), row -> {
            String key = groups.computeIfAbsent(row.text("dims"), dims -> MetricGroups.key(dims(dims), groupBy));
            series.add(row.time("recorded_at"), key, histogram(row), row.integer("grain_seconds"));
            return null;
        });
        return series.result();
    }

    private static Histogram histogram(Row row) throws SQLException {
        return Histogram.restore(row.decimal("cnt"), row.decimal("total"), row.decimal("min_val"), row.decimal("max_val"),
                row.decimal("zero_cnt"), row.text("buckets"), row.decimal("weight_squares"));
    }

    private static Map<String, String> dims(String json) {
        Map<String, String> dims = Database.stringMap(json);
        return dims == null ? Map.of() : dims;
    }

    private static Sql named(Window window, String name) {
        return Sql.within(window).add(" AND name = ?", name);
    }

    private Sql matching(Map<String, String> tagFilters) {
        Sql sql = Sql.of("");
        new TreeMap<>(tagFilters).forEach((key, value) -> {
            if (value.isEmpty()) {
                sql.add(" AND COALESCE(" + dim + ", '') = ''", key);
            } else {
                sql.add(" AND " + dim + " = ?", key, value);
            }
        });
        return sql;
    }

    @Override
    public List<DiscoveredMetric> discover(Window window) {
        Map<String, TreeSet<String>> keys = new TreeMap<>();
        embeddedSql.list(Sql.of("SELECT DISTINCT name, dims FROM metric_histograms WHERE ").add(Sql.within(window)), row ->
                keys.computeIfAbsent(row.text("name"), n -> new TreeSet<>()).addAll(dims(row.text("dims")).keySet()));
        return keys.entrySet().stream()
                .map(e -> new DiscoveredMetric(e.getKey(), new ArrayList<>(e.getValue()), "histogram", "")).toList();
    }

    @Override
    public List<String> tagValues(Window window, String metricName, String tagKey) {
        return embeddedSql.list(Sql.of("SELECT DISTINCT " + dim + " AS v FROM metric_histograms WHERE ", tagKey)
                .add(named(window, metricName))
                .add(" ORDER BY v ASC"), row -> row.text("v").isEmpty() ? null : row.text("v"));
    }

    @Override
    public List<MetricExemplar> exemplars(Window window, String metricName, Map<String, String> tagFilters, int limit) {
        return embeddedSql.list(Sql.of("SELECT recorded_at, dims, value, session_id, target FROM metric_exemplars WHERE ")
                .add(named(window, metricName)).add(matching(tagFilters))
                .add(" ORDER BY value DESC LIMIT ?", limit <= 0 || limit > MAX_EXEMPLARS ? MAX_EXEMPLARS : limit),
                row -> new MetricExemplar(window.projectId(), metricName, row.time("recorded_at"), dims(row.text("dims")),
                        row.decimal("value"), row.text("session_id"), row.text("target")));
    }
}
