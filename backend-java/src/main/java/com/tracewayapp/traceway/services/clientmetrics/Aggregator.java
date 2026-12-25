package com.tracewayapp.traceway.services.clientmetrics;

import com.tracewayapp.traceway.models.telemetry.HistogramCell;
import com.tracewayapp.traceway.models.telemetry.MetricExemplar;
import com.tracewayapp.traceway.models.telemetry.MetricPoint;
import com.tracewayapp.traceway.models.telemetry.histogram.Histogram;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.SortedMap;
import java.util.TreeMap;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;
import java.util.stream.IntStream;

/**
 * Holds the cells between two flushes. Memory is bounded by the cell limit, not by traffic: a million page views of one
 * route on one release in one minute are one cell.
 */
final class Aggregator {
    private static final int SHARDS = 64;
    /** Enough to open a replay from a bad percentile, never a list of everyone who had a bad time. */
    private static final int EXEMPLARS_PER_HOUR = 3;
    private static final int MAX_CUMULATIVE = 50_000;
    private static final Duration CUMULATIVE_IDLE = Duration.ofMinutes(15);

    /** @param period the minute of a cell, the hour of an exemplar, 0 for a cumulative series */
    private record Key(UUID projectId, String name, String dims, long period) {}

    private record Cell<T>(Map<String, String> dims, T value) {}

    private static final class Sum {
        private double value;
    }

    private record Baseline(Histogram histogram, Instant seen) {}

    /** The previous sample of a cumulative series is missing: {@code full} when there was no room to keep one. */
    record Delta(Histogram histogram, boolean full) {}

    record Drained(List<HistogramCell> histograms, List<MetricPoint> points, List<MetricExemplar> exemplars) {
        boolean isEmpty() {
            return histograms.isEmpty() && points.isEmpty() && exemplars.isEmpty();
        }
    }

    private static final class Shard {
        private Map<Key, Cell<Histogram>> histograms = new HashMap<>();
        private Map<Key, Cell<Sum>> counters = new HashMap<>();
        private List<MetricExemplar> exemplars = new ArrayList<>();
        private final Map<Key, Integer> exemplarCounts = new HashMap<>();
        private final Map<Key, Baseline> cumulative = new HashMap<>();
    }

    private final Shard[] shards = IntStream.range(0, SHARDS).mapToObj(i -> new Shard()).toArray(Shard[]::new);
    private final AtomicLong cells = new AtomicLong();
    private final long maxCells;

    Aggregator(long maxCells) {
        this.maxCells = maxCells;
    }

    long cells() {
        return cells.get();
    }

    long maxCells() {
        return maxCells;
    }

    private Shard shard(Key key) {
        int hash = key.hashCode();
        return shards[Math.floorMod(hash ^ (hash >>> 16), SHARDS)];
    }

    private static Key minuteKey(UUID projectId, String name, Instant at, SortedMap<String, String> dims) {
        return new Key(projectId, name, Dimensions.canonical(dims), at.getEpochSecond() / 60);
    }

    /** False when a new cell does not fit under the memory cap. */
    private boolean reserve() {
        if (cells.incrementAndGet() > maxCells) {
            cells.decrementAndGet();
            return false;
        }
        return true;
    }

    /** Applies a change to the cell's histogram; false when there is no room for a new cell. */
    private boolean update(UUID projectId, String name, Instant at, SortedMap<String, String> dims, Consumer<Histogram> change) {
        Key key = minuteKey(projectId, name, at, dims);
        Shard shard = shard(key);
        synchronized (shard) {
            Cell<Histogram> cell = shard.histograms.get(key);
            if (cell == null) {
                if (!reserve()) {
                    return false;
                }
                cell = new Cell<>(dims, new Histogram());
                shard.histograms.put(key, cell);
            }
            change.accept(cell.value());
            return true;
        }
    }

    boolean add(UUID projectId, String name, Instant at, SortedMap<String, String> dims, Histogram histogram) {
        return !(histogram.count() > 0) || update(projectId, name, at, dims, cell -> cell.merge(histogram));
    }

    boolean observe(UUID projectId, String name, Instant at, SortedMap<String, String> dims, double value) {
        return update(projectId, name, at, dims, cell -> cell.observe(value, 1));
    }

    boolean count(UUID projectId, String name, Instant at, SortedMap<String, String> dims, double n) {
        Key key = minuteKey(projectId, name, at, dims);
        Shard shard = shard(key);
        synchronized (shard) {
            Cell<Sum> cell = shard.counters.get(key);
            if (cell == null) {
                if (!reserve()) {
                    return false;
                }
                cell = new Cell<>(dims, new Sum());
                shard.counters.put(key, cell);
            }
            cell.value().value += n;
            return true;
        }
    }

    /** Keeps the exemplar unless its cell already has enough of them this hour. */
    void exemplar(MetricExemplar exemplar) {
        Key key = new Key(exemplar.projectId(), exemplar.name(), Dimensions.canonical(new TreeMap<>(exemplar.dims())),
                exemplar.recordedAt().getEpochSecond() / 3600);
        Shard shard = shard(key);
        synchronized (shard) {
            if (shard.exemplarCounts.merge(key, 1, Integer::sum) <= EXEMPLARS_PER_HOUR) {
                shard.exemplars.add(exemplar);
            }
        }
    }

    /** What a sample of a cumulative series added since the previous one. The first sample only sets the baseline. */
    Delta delta(UUID projectId, String name, SortedMap<String, String> tags, Histogram sample, Instant now) {
        Key key = new Key(projectId, name, Dimensions.canonical(tags), 0);
        Shard shard = shard(key);
        synchronized (shard) {
            Baseline previous = shard.cumulative.get(key);
            if (previous == null && shard.cumulative.size() >= MAX_CUMULATIVE / SHARDS) {
                return new Delta(null, true);
            }
            shard.cumulative.put(key, new Baseline(sample, now));
            if (previous == null) {
                return new Delta(null, false);
            }
            Histogram delta = sample.since(previous.histogram());
            return new Delta(delta == null ? sample : delta, false);
        }
    }

    /**
     * Hands over everything collected and starts new maps. Requests arriving during the write go into the new maps, so a slow
     * storage never blocks ingest.
     */
    Drained drain(Instant now) {
        Drained out = new Drained(new ArrayList<>(), new ArrayList<>(), new ArrayList<>());
        long hour = now.getEpochSecond() / 3600;
        for (Shard shard : shards) {
            Map<Key, Cell<Histogram>> histograms;
            Map<Key, Cell<Sum>> counters;
            synchronized (shard) {
                histograms = shard.histograms;
                counters = shard.counters;
                out.exemplars().addAll(shard.exemplars);
                shard.histograms = new HashMap<>();
                shard.counters = new HashMap<>();
                shard.exemplars = new ArrayList<>();
                shard.exemplarCounts.keySet().removeIf(key -> key.period() < hour - 1);
                shard.cumulative.values().removeIf(b -> Duration.between(b.seen(), now).compareTo(CUMULATIVE_IDLE) > 0);
            }
            histograms.forEach((key, cell) -> out.histograms().add(new HistogramCell(key.projectId(), key.name(),
                    Instant.ofEpochSecond(key.period() * 60), cell.dims(), cell.value())));
            counters.forEach((key, cell) -> out.points().add(new MetricPoint(key.projectId(), key.name(), cell.value().value,
                    cell.dims(), Instant.ofEpochSecond(key.period() * 60))));
            cells.addAndGet(-(histograms.size() + counters.size()));
        }
        return out;
    }
}
