package com.tracewayapp.traceway.repositories.telemetry.clickhouse;

import com.tracewayapp.traceway.config.ClickHouseStorage;
import com.tracewayapp.traceway.models.telemetry.DiscoveredMetric;
import com.tracewayapp.traceway.models.telemetry.MetricExemplar;
import com.tracewayapp.traceway.models.telemetry.histogram.Histogram;
import com.tracewayapp.traceway.models.telemetry.histogram.HistogramSeries;
import com.tracewayapp.traceway.models.telemetry.search.Window;
import com.tracewayapp.traceway.repositories.telemetry.HistogramDimensions;
import com.tracewayapp.traceway.repositories.telemetry.HistogramReads;
import com.tracewayapp.traceway.repositories.telemetry.MetricGroups;
import com.tracewayapp.traceway.repositories.telemetry.Sql;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.stream.Collectors;
import org.springframework.stereotype.Repository;

@Repository
@ClickHouseStorage
public class ClickHouseHistogramReads implements HistogramReads {
    private static final int MAX_EXEMPLARS = 50;
    private static final int MAX_TAG_VALUES = 1000;

    private final ClickHouseSql clickHouseSql;
    private final ClickHouseHistograms clickHouseHistograms;

    ClickHouseHistogramReads(ClickHouseSql clickHouseSql, ClickHouseHistograms clickHouseHistograms) {
        this.clickHouseSql = clickHouseSql;
        this.clickHouseHistograms = clickHouseHistograms;
    }

    /** Names the groups the way the series of point metrics are. */
    private record Named(HistogramSeries series) implements ClickHouseHistograms.Collector {
        @Override
        public void add(long epochSeconds, List<String> values, Histogram histogram, int grainSeconds) {
            series.add(Instant.ofEpochSecond(epochSeconds), MetricGroups.key(values), histogram, grainSeconds);
        }
    }

    @Override
    public HistogramSeries.Result query(Window window, String name, int intervalMinutes, Map<String, String> tagFilters,
                                        List<String> groupBy, int maxGroups) {
        int minutes = Math.max(1, intervalMinutes);
        Sql matching = Sql.of("");
        new TreeMap<>(tagFilters).forEach((key, value) ->
                matching.add(" AND ").add(ClickHouseHistograms.dimension(key)).add(" = ?", value));
        return clickHouseHistograms.collect(new ClickHouseHistograms.Query(window, name, minutes, matching, groupBy, maxGroups),
                () -> new Named(new HistogramSeries(minutes, maxGroups))).series().result();
    }

    /** From the rollup per hour, which has every combination of dimensions in far fewer rows. */
    private static Window hours(Window window) {
        return new Window(window.projectId(), window.from().truncatedTo(ChronoUnit.HOURS), window.to());
    }

    @Override
    public List<DiscoveredMetric> discover(Window window) {
        Map<String, TreeSet<String>> keys = new TreeMap<>();
        clickHouseSql.list(Sql.of("SELECT name, groupUniqArrayArray(mapKeys(tags)) AS tag_keys, " + HistogramDimensions.COLUMNS
                .stream().map(column -> "max(" + column + " != '') AS has_" + column).collect(Collectors.joining(", "))
                + " FROM metric_histograms_1h WHERE ").add(Sql.within(hours(window))).add(" GROUP BY name"), row -> {
                    TreeSet<String> found = new TreeSet<>(row.texts("tag_keys"));
                    HistogramDimensions.COLUMNS.stream().filter(column -> row.flag("has_" + column))
                            .map(HistogramDimensions::key).forEach(found::add);
                    return keys.put(row.text("name"), found);
                });
        return keys.entrySet().stream()
                .map(e -> new DiscoveredMetric(e.getKey(), List.copyOf(e.getValue()), "histogram", "")).toList();
    }

    @Override
    public List<String> tagValues(Window window, String metricName, String tagKey) {
        return clickHouseSql.list(Sql.of("SELECT DISTINCT ").add(ClickHouseHistograms.dimension(tagKey))
                .add(" AS tag_value FROM metric_histograms_1h WHERE ").add(ClickHouseHistograms.named(hours(window), metricName))
                .add(" AND tag_value != '' ORDER BY tag_value ASC LIMIT " + MAX_TAG_VALUES), row -> row.text("tag_value"));
    }

    @Override
    public List<MetricExemplar> exemplars(Window window, String metricName, Map<String, String> tagFilters, int limit) {
        Sql sql = Sql.of("SELECT recorded_at, dims, value, session_id, target FROM metric_exemplars WHERE ")
                .add(ClickHouseHistograms.named(window, metricName));
        new TreeMap<>(tagFilters).forEach((key, value) -> sql.add(" AND dims[?] = ?", key, value));
        return clickHouseSql.list(sql.add(" ORDER BY value DESC LIMIT ?",
                limit <= 0 || limit > MAX_EXEMPLARS ? MAX_EXEMPLARS : limit),
                row -> new MetricExemplar(window.projectId(), metricName, row.time("recorded_at"), row.map("dims"),
                        row.decimal("value"), row.text("session_id"), row.text("target")));
    }
}
