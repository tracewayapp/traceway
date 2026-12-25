package com.tracewayapp.traceway.repositories.telemetry.clickhouse;

import com.tracewayapp.traceway.config.ClickHouseStorage;
import com.tracewayapp.traceway.models.telemetry.histogram.Histogram;
import com.tracewayapp.traceway.models.telemetry.search.Window;
import com.tracewayapp.traceway.query.promql.engine.Interruption;
import com.tracewayapp.traceway.query.promql.labels.Matcher;
import com.tracewayapp.traceway.query.promquery.HistogramCollector;
import com.tracewayapp.traceway.query.promquery.HistogramGroups;
import com.tracewayapp.traceway.query.promquery.HistogramMetric;
import com.tracewayapp.traceway.query.promquery.HistogramRead;
import com.tracewayapp.traceway.query.promquery.PointRead;
import com.tracewayapp.traceway.query.promquery.PointSeries;
import com.tracewayapp.traceway.query.promquery.Resolution;
import com.tracewayapp.traceway.repositories.telemetry.HistogramReads;
import com.tracewayapp.traceway.repositories.telemetry.MetricStore;
import com.tracewayapp.traceway.repositories.telemetry.Sql;
import com.tracewayapp.traceway.repositories.telemetry.sql.ClickHouseRead;
import com.tracewayapp.traceway.repositories.telemetry.sql.SqlRead;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.stereotype.Repository;

/** Metrics in ClickHouse, which keeps points for a week and rollups per minute, hour and day for longer. */
@Repository
@ClickHouseStorage
public class ClickHouseMetricStore implements MetricStore {
    /** The rows a table is about to drop are left alone. */
    private static final Duration TTL_MARGIN = Duration.ofHours(24);

    private final HistogramReads histogramReads;
    private final ClickHouseRead clickHouseRead;
    private final ClickHouseHistograms clickHouseHistograms;

    ClickHouseMetricStore(HistogramReads histogramReads, ClickHouseRead clickHouseRead,
            ClickHouseHistograms clickHouseHistograms) {
        this.histogramReads = histogramReads;
        this.clickHouseRead = clickHouseRead;
        this.clickHouseHistograms = clickHouseHistograms;
    }

    /** @param kept null for ever */
    private record Tier(String table, Duration kept) {
        static Tier of(Resolution resolution) {
            return switch (resolution) {
                case RAW -> new Tier("metric_points", Duration.ofDays(7));
                case MINUTE -> new Tier("metric_points_1m", Duration.ofDays(30));
                case HOUR -> new Tier("metric_points_1h", Duration.ofDays(365));
                case DAY -> new Tier("metric_points_1d", null);
            };
        }

        boolean holds(Duration age) {
            return kept == null || age.compareTo(kept.minus(TTL_MARGIN)) < 0;
        }
    }

    @Override
    public Resolution resolution(Instant oldest, Resolution wanted) {
        Duration age = Duration.between(oldest, Instant.now());
        for (Resolution resolution : Resolution.values()) {
            if (resolution.compareTo(wanted) >= 0 && Tier.of(resolution).holds(age)) {
                return resolution;
            }
        }
        return Resolution.DAY;
    }

    /** The rollup per day has every name the points have, in a few rows a day. */
    @Override
    public List<String> pointMetrics(UUID projectId, Instant from, Instant to, Interruption interruption) {
        List<String> names = new ArrayList<>();
        clickHouseRead.run(new SqlRead().add("SELECT DISTINCT name FROM metric_points_1d WHERE project_id = ? AND recorded_at >= ?"
            + " AND recorded_at <= ? ORDER BY name", projectId, from.minus(Duration.ofDays(1)), to), interruption,
            row -> names.add(row.text("name")));
        return names;
    }

    @Override
    public List<PointSeries> points(UUID projectId, PointRead read, Interruption interruption) {
        if (read.names().isEmpty()) {
            return List.of();
        }
        List<PointSeries> series = new ArrayList<>();
        long[] samples = {0};
        clickHouseRead.run(read.seriesOnly() ? series(projectId, read) : samples(projectId, read), interruption, row -> {
            Map<String, String> tags = row.map("series");
            long[] times = read.seriesOnly() ? new long[0] : row.numbers("times");
            samples[0] += times.length;
            if (read.maxSamples() > 0 && samples[0] > read.maxSamples()) {
                throw new PointRead.TooManySamples();
            }
            return series.add(new PointSeries(row.text("name"), tags, times,
                read.seriesOnly() ? new double[0] : row.decimals("measured")));
        });
        return series;
    }

    /**
     * Every table has every series; the finest one that still covers the range has the fewest from outside it. The points are
     * not read: the label endpoints ask often, and the rollup per minute is far smaller and only a minute less exact.
     */
    private SqlRead series(UUID projectId, PointRead read) {
        Resolution resolution = resolution(read.from(), Resolution.MINUTE);
        SqlRead query = new SqlRead().add("SELECT name, mapSort(tags) AS series");
        matching(query, projectId, read, resolution);
        query.add(" GROUP BY name, series");
        return limited(query, read);
    }

    private static SqlRead samples(UUID projectId, PointRead read) {
        SqlRead stored = new SqlRead().add("SELECT name, mapSort(tags) AS series, toUnixTimestamp64Milli(recorded_at) AS at, ");
        boolean raw = read.resolution() == Resolution.RAW;
        if (raw) {
            stored.add("value AS measure");
        } else {
            value(stored, read);
        }
        matching(stored, projectId, read, read.resolution());
        stored.add(raw ? "" : " GROUP BY name, series, recorded_at");
        return new SqlRead().add("SELECT name, series, arrayMap(x -> x.1, points) AS times, arrayMap(x -> x.2, points) AS measured"
            + " FROM (SELECT name, series, arraySort(groupArray((at, measure))) AS points FROM (").add(limited(stored, read))
            .add(") GROUP BY name, series)");
    }

    /** What a rollup row stands for, as {@link PointRead#value} chooses it. */
    private static void value(SqlRead query, PointRead read) {
        String picked = switch (read.pick()) {
            case AVERAGE -> "sumMerge(sum_val) / countMerge(count_val)";
            case MIN -> "minMerge(min_val)";
            case MAX -> "maxMerge(max_val)";
        };
        if (read.pick() == PointRead.Pick.AVERAGE && !read.counters().isEmpty()) {
            query.add("if(name IN (?), maxMerge(max_val), " + picked + ")", List.copyOf(read.counters()));
        } else {
            query.add(picked);
        }
        query.add(" AS measure");
    }

    /** A rollup row has the time its bucket starts, which for the first one is before the range. */
    private static void matching(SqlRead query, UUID projectId, PointRead read, Resolution resolution) {
        long step = Math.max(resolution.seconds(), 1);
        Instant from = resolution == Resolution.RAW ? read.from()
            : Instant.ofEpochSecond(Math.floorDiv(read.from().getEpochSecond(), step) * step);
        query.add(" FROM " + Tier.of(resolution).table() + " WHERE project_id = ? AND name IN (?) AND recorded_at >= ?"
            + " AND recorded_at <= ?", projectId, read.names(), from, read.to());
        for (PointRead.TagFilter filter : read.filters()) {
            if (filter.isExact()) {
                query.add(" AND tags[?] = ?", filter.key(), filter.value());
            } else {
                // The index on the values skips rows before a key is compared with the pattern.
                query.add(" AND has(mapValues(tags), ?) AND arrayExists((k, v) -> k LIKE ? AND v = ?, mapKeys(tags), mapValues(tags))",
                    filter.value(), filter.key().replace("\\", "\\\\").replace("%", "\\%"), filter.value());
            }
        }
    }

    private static SqlRead limited(SqlRead query, PointRead read) {
        return read.maxSamples() > 0 ? query.add(" LIMIT " + (read.maxSamples() + 1L)) : query;
    }

    @Override
    public List<HistogramMetric> histogramMetrics(UUID projectId, Instant from, Instant to, Interruption interruption) {
        return ClickHouseRead.within(interruption, () -> histogramReads.discover(new Window(projectId, from, to)).stream()
            .map(metric -> new HistogramMetric(metric.name(), metric.tagKeys())).toList());
    }

    private record Merged(HistogramCollector groups) implements ClickHouseHistograms.Collector {
        @Override
        public void add(long epochSeconds, List<String> values, Histogram histogram, int grainSeconds) {
            groups.add(epochSeconds, values, histogram, grainSeconds);
        }
    }

    /** The busiest groups are chosen among those the matchers leave; {@code keep} then drops some of them. */
    @Override
    public HistogramGroups histograms(UUID projectId, HistogramRead read, Interruption interruption) {
        Sql matching = Sql.of("");
        read.matchers().forEach(matcher -> add(matching, matcher));
        int minutes = Math.max(read.intervalMinutes(), 1);
        HistogramGroups found = ClickHouseRead.within(interruption, () -> clickHouseHistograms.collect(
            new ClickHouseHistograms.Query(new Window(projectId, read.from(), read.to()), read.name(), minutes, matching,
                read.groupBy(), read.maxGroups()),
            () -> new Merged(new HistogramCollector(minutes, read.groupBy(), read.maxGroups())))).groups().result();
        return new HistogramGroups(found.groups().stream().filter(group -> read.keep().test(group.tags())).toList(), found.truncated());
    }

    private static void add(Sql sql, Matcher matcher) {
        Sql dimension = ClickHouseHistograms.dimension(matcher.name());
        String anchored = "(?s)^(?:" + matcher.value() + ")$";
        switch (matcher.type()) {
            case EQUAL -> sql.add(" AND ").add(dimension).add(" = ?", matcher.value());
            case NOT_EQUAL -> sql.add(" AND ").add(dimension).add(" != ?", matcher.value());
            case REGEXP -> sql.add(" AND match(").add(dimension).add(", ?)", anchored);
            case NOT_REGEXP -> sql.add(" AND NOT match(").add(dimension).add(", ?)", anchored);
        }
    }
}
