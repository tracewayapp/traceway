package com.tracewayapp.traceway.services.clientmetrics;

import com.tracewayapp.traceway.models.telemetry.MetricExemplar;
import com.tracewayapp.traceway.models.telemetry.histogram.Histogram;
import com.tracewayapp.traceway.services.clientmetrics.Metric.Shape;
import com.tracewayapp.traceway.util.Strings;
import com.tracewayapp.traceway.util.Uuids;
import io.opentelemetry.proto.collector.metrics.v1.ExportMetricsServiceRequest;
import io.opentelemetry.proto.metrics.v1.AggregationTemporality;
import io.opentelemetry.proto.metrics.v1.Exemplar;
import io.opentelemetry.proto.metrics.v1.MetricOrBuilder;
import io.opentelemetry.proto.metrics.v1.ResourceMetrics;
import java.time.Duration;
import java.time.Instant;
import java.util.EnumMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.SortedMap;
import java.util.TreeMap;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.LongAdder;
import java.util.function.Supplier;

/**
 * Aggregates performance metrics of browsers and mobile apps in memory. A client metric is a distribution over a population,
 * never a time series per client: the stored unit is a histogram per (project, metric, dimensions, minute). A request only
 * touches memory; a flush every few seconds writes one batch per table.
 */
public final class ClientMetricsPipeline {
    /** Caps a client metrics request, raw and decompressed. A payload of a whole session is a few KB. */
    public static final int MAX_BODY_BYTES = 64 << 10;
    /** Marks a resource whose SDK sends its performance numbers as aggregates, so its events are not counted again. */
    public static final String AGGREGATED_ATTRIBUTE = "traceway.metrics";
    public static final String AGGREGATED_VALUE = "aggregated";

    private static final int MAX_POINTS_PER_REQUEST = 2000;
    private static final double MAX_COUNT = MAX_POINTS_PER_REQUEST * 1000.0;
    private static final double MAX_CUSTOM_VALUE = 1e12;
    private static final int MAX_BATCH_ID_LENGTH = 64;
    private static final int MAX_TARGET_LENGTH = 100;

    private final PipelineConfig config;
    private final MetricSink sink;
    private final Guard guard;
    private final GuardSync guardSync;
    private final Aggregator aggregator;
    private final AddressLimiter limiter;
    private final BatchFilter batches;

    private final LongAdder requests = new LongAdder();
    private final LongAdder observations = new LongAdder();
    private final LongAdder folded = new LongAdder();
    private final LongAdder duplicates = new LongAdder();
    private final LongAdder flushes = new LongAdder();
    private final AtomicLong lastFlushMs = new AtomicLong();
    private final AtomicLong lastFlushRows = new AtomicLong();
    private final Map<DropReason, LongAdder> dropped = new EnumMap<>(DropReason.class);

    private final AtomicBoolean started = new AtomicBoolean();
    private final CountDownLatch stopping = new CountDownLatch(1);
    private volatile Thread flusher;

    public ClientMetricsPipeline(MetricSink sink, PipelineConfig config) {
        this.sink = sink;
        this.config = config;
        this.guard = new Guard(config.seriesBudget());
        this.guardSync = new GuardSync(guard, config);
        this.aggregator = new Aggregator(config.maxCells());
        this.limiter = new AddressLimiter(config.observationsPerMinute(), config.instances());
        this.batches = new BatchFilter(config.dedupMegabytes(), Instant.now());
        for (DropReason reason : DropReason.values()) {
            dropped.put(reason, new LongAdder());
        }
    }

    /** Runs the flush loop. A crash loses at most one interval, which is accepted for statistics. */
    public void start() {
        if (!started.compareAndSet(false, true)) {
            return;
        }
        syncState(Instant.now());
        flusher = Thread.ofVirtual().name("client-metrics-flush").start(() -> {
            try {
                while (!stopping.await(config.flushInterval().toMillis(), TimeUnit.MILLISECONDS)) {
                    flush();
                    syncState(Instant.now());
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        });
    }

    public void stop() {
        stopping.countDown();
        Thread running = flusher;
        if (running != null) {
            try {
                running.join(Duration.ofSeconds(5));
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
        flush();
    }

    void syncState(Instant now) {
        guardSync.run(now);
    }

    /** Writes what was collected: one batch per table, however many requests fed it. */
    public synchronized void flush() {
        long started = System.nanoTime();
        Instant now = Instant.now();
        Aggregator.Drained out = aggregator.drain(now);
        limiter.prune(now);
        if (out.isEmpty()) {
            return;
        }
        write(() -> sink.writeHistograms(out.histograms()), out.histograms().size());
        write(() -> sink.writePoints(out.points()), out.points().size());
        write(() -> sink.writeExemplars(out.exemplars()), 0);
        flushes.increment();
        lastFlushRows.set(out.histograms().size() + out.points().size());
        lastFlushMs.set((System.nanoTime() - started) / 1_000_000);
        seenMetrics(out).forEach((projectId, metrics) -> config.onMetrics().seen(projectId, List.copyOf(metrics)));
    }

    private void write(Runnable batch, int rows) {
        try {
            batch.run();
        } catch (RuntimeException e) {
            drop(DropReason.FLUSH_FAILED, rows);
            config.onError().accept(e);
        }
    }

    private static Map<UUID, Set<SeenMetric>> seenMetrics(Aggregator.Drained out) {
        Map<UUID, Set<SeenMetric>> seen = new TreeMap<>();
        out.histograms().forEach(cell -> seen.computeIfAbsent(cell.projectId(), id -> new LinkedHashSet<>())
                .add(new SeenMetric(cell.name(), unitOf(cell.name()), true)));
        out.points().forEach(point -> {
            String unit = unitOf(point.name());
            seen.computeIfAbsent(point.projectId(), id -> new LinkedHashSet<>())
                    .add(new SeenMetric(point.name(), unit.isEmpty() ? "count" : unit, false));
        });
        return seen;
    }

    private static String unitOf(String name) {
        Metric metric = MetricCatalog.find(name);
        return metric == null ? "" : metric.unit();
    }

    private void drop(DropReason reason, int n) {
        dropped.get(reason).add(n);
    }

    /** Adds one OTLP metrics request of a client project. Nothing is written: its samples are in memory when this returns. */
    public IngestResult ingest(UUID projectId, ExportMetricsServiceRequest request, Client client, Instant now) {
        requests.increment();
        Request state = new Request(projectId, now);
        for (ResourceMetrics batch : request.getResourceMetricsList()) {
            state.add(batch, client);
        }
        observations.add(state.accepted);
        return new IngestResult(state.accepted, state.refused);
    }

    /** One OTLP request being added. */
    private final class Request {
        private final UUID projectId;
        private final Instant now;
        private int points;
        private int accepted;
        private int refused;

        Request(UUID projectId, Instant now) {
            this.projectId = projectId;
            this.now = now;
        }

        private void refuse(DropReason reason, int n) {
            drop(reason, n);
            refused += n;
        }

        void add(ResourceMetrics batch, Client client) {
            Map<String, String> resource = PayloadContext.attributes(batch.getResource().getAttributesList());
            String batchId = resource.getOrDefault("traceway.batch_id", "");
            // Every payload is recorded, and only a resend is checked: a first upload is never refused because the filter
            // happens to know its bits.
            if (!batchId.isEmpty() && Strings.utf8Length(batchId) <= MAX_BATCH_ID_LENGTH
                    && batches.seen(projectId, batchId, now) && "true".equals(resource.get("traceway.retry"))) {
                duplicates.increment();
                refuse(DropReason.DUPLICATE, countPoints(batch));
                return;
            }
            PayloadContext context = PayloadContext.of(resource, client, now);
            batch.getScopeMetricsList().forEach(scope -> scope.getMetricsList().forEach(metric -> add(metric, context)));
        }

        private void add(MetricOrBuilder sent, PayloadContext context) {
            Metric known = MetricCatalog.find(sent.getName());
            switch (sent.getDataCase()) {
                case EXPONENTIAL_HISTOGRAM -> {
                    var data = sent.getExponentialHistogram();
                    if (!isDelta(data.getAggregationTemporality())) {
                        refuse(DropReason.TEMPORALITY, data.getDataPointsCount());
                        return;
                    }
                    data.getDataPointsList().forEach(point -> addPoint(known, Shape.DISTRIBUTION, () ->
                            addHistogram(projectId, sent.getName(), known, context,
                                    PayloadContext.attributes(point.getAttributesList()), point.getTimeUnixNano(),
                                    Histograms.of(point, context.weight()), point.getExemplarsList(), now)));
                }
                case HISTOGRAM -> {
                    var data = sent.getHistogram();
                    if (!isDelta(data.getAggregationTemporality())) {
                        refuse(DropReason.TEMPORALITY, data.getDataPointsCount());
                        return;
                    }
                    data.getDataPointsList().forEach(point -> addPoint(known, Shape.DISTRIBUTION, () ->
                            addHistogram(projectId, sent.getName(), known, context,
                                    PayloadContext.attributes(point.getAttributesList()), point.getTimeUnixNano(),
                                    Histograms.of(point, context.weight()), point.getExemplarsList(), now)));
                }
                case SUM -> {
                    var data = sent.getSum();
                    // A cumulative counter needs an identity per client to be differenced, which is exactly what client
                    // metrics do not keep.
                    if (!isDelta(data.getAggregationTemporality()) || !data.getIsMonotonic()) {
                        refuse(DropReason.TEMPORALITY, data.getDataPointsCount());
                        return;
                    }
                    data.getDataPointsList().forEach(point -> addPoint(known, Shape.COUNTER, () ->
                            addCount(projectId, sent.getName(), known, context,
                                    PayloadContext.attributes(point.getAttributesList()), point.getTimeUnixNano(),
                                    point.hasAsInt() ? point.getAsInt() : point.getAsDouble(), now)));
                }
                // A wall-clock sample of one device says nothing about a population.
                case GAUGE -> refuse(DropReason.UNSUPPORTED, sent.getGauge().getDataPointsCount());
                default -> refuse(DropReason.UNSUPPORTED, 1);
            }
        }

        private void addPoint(Metric known, Shape shape, Supplier<DropReason> add) {
            points++;
            DropReason reason = points > MAX_POINTS_PER_REQUEST ? DropReason.REQUEST_LIMIT
                    : known != null && known.shape() != shape ? DropReason.UNSUPPORTED : add.get();
            if (reason == null) {
                accepted++;
            } else {
                refuse(reason, 1);
            }
        }
    }

    private static boolean isDelta(AggregationTemporality temporality) {
        return temporality == AggregationTemporality.AGGREGATION_TEMPORALITY_DELTA;
    }

    private static int countPoints(ResourceMetrics batch) {
        return batch.getScopeMetricsList().stream().flatMap(scope -> scope.getMetricsList().stream())
                .mapToInt(metric -> switch (metric.getDataCase()) {
                    case EXPONENTIAL_HISTOGRAM -> metric.getExponentialHistogram().getDataPointsCount();
                    case HISTOGRAM -> metric.getHistogram().getDataPointsCount();
                    case SUM -> metric.getSum().getDataPointsCount();
                    case GAUGE -> metric.getGauge().getDataPointsCount();
                    default -> 0;
                }).sum();
    }

    /** Null when the histogram was added. */
    private DropReason addHistogram(UUID projectId, String name, Metric metric, PayloadContext context,
            Map<String, String> attributes, long unixNanos, Histogram histogram, List<Exemplar> exemplars, Instant now) {
        if (!(histogram.count() > 0)) {
            return null;
        }
        Instant at = context.sampleTime(unixNanos, now);
        if (at == null) {
            return DropReason.LATE;
        }
        if (!limiter.allow(projectId, context.client().ip(), histogram.count() / context.weight(), now)) {
            return DropReason.RATE_LIMIT;
        }
        Guard.Resolved resolved = resolve(projectId, name, metric, context, attributes, now);
        if (resolved.reason() != null) {
            return resolved.reason();
        }
        double limit = metric != null && metric.max() > 0 ? metric.max() : MAX_CUSTOM_VALUE;
        histogram.clamp(limit);
        if (!aggregator.add(projectId, name, at, resolved.dims(), histogram)) {
            return DropReason.MEMORY;
        }
        for (Exemplar exemplar : exemplars) {
            Map<String, String> filtered = PayloadContext.attributes(exemplar.getFilteredAttributesList());
            String sessionId = filtered.getOrDefault("session.id", "");
            if (Uuids.parse(sessionId) != null) {
                String target = Strings.truncateUtf8(filtered.getOrDefault("traceway.target", ""), MAX_TARGET_LENGTH);
                aggregator.exemplar(new MetricExemplar(projectId, name, at, resolved.dims(),
                        Math.min(exemplar.getAsDouble(), limit), sessionId, target));
            }
        }
        return null;
    }

    /** Null when the events were counted. */
    private DropReason addCount(UUID projectId, String name, Metric metric, PayloadContext context,
            Map<String, String> attributes, long unixNanos, double sent, Instant now) {
        if (!(sent > 0)) {
            return null;
        }
        Instant at = context.sampleTime(unixNanos, now);
        if (at == null) {
            return DropReason.LATE;
        }
        double value = Math.min(sent, MAX_COUNT);
        // A catalog counter counts events, so its value is what one address may add per minute. An app's own counter may
        // count anything (bytes, cents) and is charged as one point.
        double cost = 1;
        if (metric != null) {
            value = metric.perUser() ? Math.min(value, 1) : value;
            cost = value / metric.eventsPerCost();
        }
        if (!limiter.allow(projectId, context.client().ip(), cost, now)) {
            return DropReason.RATE_LIMIT;
        }
        Guard.Resolved resolved = resolve(projectId, name, metric, context, attributes, now);
        if (resolved.reason() != null) {
            return resolved.reason();
        }
        return aggregator.count(projectId, name, at, resolved.dims(), value * context.weight()) ? null : DropReason.MEMORY;
    }

    private Guard.Resolved resolve(UUID projectId, String name, Metric metric, PayloadContext context,
            Map<String, String> attributes, Instant now) {
        Guard.Resolved resolved =
                guard.resolve(projectId, name, metric, context.resource(), attributes, context.client().country(), now);
        folded.add(resolved.folded());
        return resolved;
    }

    /** Adds one observation of a catalog distribution: the path of SDKs that only send performance events. */
    public void observe(UUID projectId, Observation observation, Client client, Instant now) {
        DropReason reason = tryObserve(projectId, observation, client, now);
        if (reason == null) {
            observations.increment();
        } else {
            drop(reason, 1);
        }
    }

    private DropReason tryObserve(UUID projectId, Observation observation, Client client, Instant now) {
        Metric metric = MetricCatalog.find(observation.name());
        if (metric == null || metric.shape() != Shape.DISTRIBUTION) {
            return DropReason.UNKNOWN_METRIC;
        }
        if (!(observation.value() >= 0)) {
            return DropReason.UNSUPPORTED;
        }
        if (!PayloadContext.isRecent(observation.at(), now)) {
            return DropReason.LATE;
        }
        if (!limiter.allow(projectId, client.ip(), 1, now)) {
            return DropReason.RATE_LIMIT;
        }
        Guard.Resolved resolved = resolve(projectId, observation.name(), metric,
                PayloadContext.of(observation.resource(), client, now), observation.attributes(), now);
        if (resolved.reason() != null) {
            return resolved.reason();
        }
        return aggregator.observe(projectId, observation.name(), observation.at(), resolved.dims(),
                Math.min(observation.value(), metric.max())) ? null : DropReason.MEMORY;
    }

    /**
     * Adds a histogram of a backend project, whose token is private and whose tags are its own business: no catalog, no caps.
     * A cumulative series is differenced first.
     */
    public void addSeries(UUID projectId, String name, Instant at, SortedMap<String, String> tags, Histogram sample,
            boolean cumulative, Instant now) {
        Histogram added = sample;
        if (cumulative) {
            Aggregator.Delta delta = aggregator.delta(projectId, name, tags, sample, now);
            if (delta.full()) {
                drop(DropReason.MEMORY, 1);
            }
            added = delta.histogram();
        }
        if (added == null) {
            return;
        }
        if (aggregator.add(projectId, name, at, tags, added)) {
            observations.increment();
        } else {
            drop(DropReason.MEMORY, 1);
        }
    }

    public HealthStats snapshot() {
        Map<String, Long> reasons = new TreeMap<>();
        dropped.forEach((reason, n) -> reasons.put(reason.key(), n.sum()));
        return new HealthStats(requests.sum(), observations.sum(), aggregator.cells(), aggregator.maxCells(), folded.sum(),
                flushes.sum(), lastFlushMs.get(), lastFlushRows.get(), duplicates.sum(), reasons,
                reasons.values().stream().mapToLong(Long::longValue).sum());
    }
}
