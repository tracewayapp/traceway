package com.tracewayapp.traceway.query.traceql;

import com.tracewayapp.traceway.query.DeepStack;
import com.tracewayapp.traceway.query.QueryError;
import com.tracewayapp.traceway.query.promql.engine.FloatPoints;
import com.tracewayapp.traceway.query.promql.engine.Interruption;
import com.tracewayapp.traceway.query.text.QueryDuration;
import com.tracewayapp.traceway.repositories.telemetry.SpanStore;
import com.tracewayapp.traceway.util.PortableMath;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;
import java.util.function.ToDoubleFunction;

/**
 * Evaluates metrics queries. SQL narrows the read to the traces that can match, and every span is then checked against its
 * stored OTLP payload.
 */
final class TraceEngine {
    /** How far around the range the other spans of a matching trace are read, as in every read of a trace. */
    private static final Duration MARGIN = Duration.ofHours(24);
    /** Whole traces are read with the margin on both sides and metrics one step earlier; all of it has to fit nanoseconds. */
    private static final Instant EARLIEST = Instant.EPOCH.plusNanos(Long.MIN_VALUE).plus(TraceQuery.MAX_RANGE).plus(MARGIN);
    private static final Instant LATEST = Instant.EPOCH.plusNanos(Long.MAX_VALUE).minus(MARGIN);

    private final SpanStore store;
    private final TraceLimits limits;

    TraceEngine(SpanStore store, TraceLimits limits) {
        this.store = store;
        this.limits = limits;
    }

    List<SpanSeries> metrics(TraceMetricsRequest request) {
        if (!request.query().isMetric()) {
            throw QueryError.badData("the query has no metrics function such as rate() or count_over_time()");
        }
        requireRange(request.start(), request.end());
        Duration step = request.step() == null ? Duration.ZERO : request.step();
        if (step.isNegative() || step.compareTo(TraceQuery.MAX_RANGE) > 0) {
            throw QueryError.badData("step must be between zero and " + QueryDuration.format(TraceQuery.MAX_RANGE.toNanos()));
        }
        SampleTimes times = SampleTimes.of(request.start(), request.end(), step);
        Interruption interruption = request.interruption() == null ? Interruption.after(TraceQuery.TIMEOUT)
            : request.interruption().within(TraceQuery.TIMEOUT);
        return TraceErrors.reporting(interruption, () -> DeepStack.call(() -> evaluate(request, times, interruption)));
    }

    static void requireRange(Instant start, Instant end) {
        if (end.isBefore(start)) {
            throw QueryError.badData("the end must not be before the start");
        }
        if (Duration.between(start, end).compareTo(TraceQuery.MAX_RANGE) > 0) {
            throw QueryError.badData("the range is longer than the " + QueryDuration.format(TraceQuery.MAX_RANGE.toNanos())
                + " a query may read");
        }
        if (start.isBefore(EARLIEST) || end.isAfter(LATEST)) {
            throw QueryError.badData("the time range is outside the supported nanosecond timestamps");
        }
    }

    private List<SpanSeries> evaluate(TraceMetricsRequest request, SampleTimes times, Interruption interruption) {
        TraceqlQuery query = request.query();
        SpanMetric metric = query.metric();
        MetricGrid grid = new MetricGrid(limits, times.count(), Math.max(1, metric.quantiles().size()));
        SpanComparison comparison = metric.comparison() == null ? null : new SpanComparison(metric.comparison(), grid, interruption);
        Selector selector = new Selector(interruption);
        SpanSelect select = new SpanSelect(request.projectId(), times.after(), request.end(), SpanCondition.of(query), !isSpanLocal(query),
            MARGIN);
        streamTraces(select, query.tagFilters(), interruption, trace -> {
            List<SelectedSpan> spans = trace.spans().stream().map(SelectedSpan::of).toList();
            for (List<SelectedSpan> set : selector.select(query.pipeline(), spans)) {
                for (SelectedSpan span : set) {
                    interruption.check("span aggregation");
                    int point = times.covering(span.span().start());
                    if (point >= 0 && comparison != null) {
                        comparison.observe(span.span(), point);
                    } else if (point >= 0) {
                        observe(metric, span, point, grid);
                    }
                }
            }
        });
        Collection<MetricGrid.Row> rows = comparison == null ? grid.rows().values() : comparison.rows();
        List<SpanSeries> series = new ArrayList<>();
        for (MetricGrid.Row row : rows) {
            interruption.check("result assembly");
            addSeries(metric, row, times, series);
        }
        return query.ranking() == null ? series : SpanRanking.apply(query.ranking(), series, interruption);
    }

    /** Whether everything the query reads belongs to the span itself, so that the rest of its trace need not be read. */
    static boolean isSpanLocal(TraceqlQuery query) {
        if (query.pipeline().stages().size() != 1 || !(query.pipeline().stages().getFirst()
            instanceof Pipeline.Selection(SpansetExpr.Filter filter))) {
            return false;
        }
        List<Attribute> read = new ArrayList<>();
        FieldExpr.forEachAttribute(filter.condition(), read::add);
        SpanMetric metric = query.metric();
        read.addAll(metric.groupBy());
        if (metric.attribute() != null) {
            read.add(metric.attribute());
        }
        if (metric.comparison() != null) {
            FieldExpr.forEachAttribute(metric.comparison().selection().condition(), read::add);
        }
        return read.stream().noneMatch(Attribute::isOfTrace);
    }

    private void streamTraces(SpanSelect select, Map<String, String> tags, Interruption interruption, Consumer<Trace> consumer) {
        TraceReader reader = new TraceReader(tags, interruption, consumer);
        store.stream(select, interruption, reader::add);
        reader.flush();
    }

    /** Puts the stored spans of a trace together, which arrive one after the other. */
    private final class TraceReader {
        private final Map<String, String> tags;
        private final Interruption interruption;
        private final Consumer<Trace> consumer;
        private final Map<String, StoredSpan> spans = new HashMap<>();
        private String traceId = "";
        private long bytes;
        private int read;

        TraceReader(Map<String, String> tags, Interruption interruption, Consumer<Trace> consumer) {
            this.tags = tags;
            this.interruption = interruption;
            this.consumer = consumer;
        }

        void add(StoredSpan span) {
            interruption.check("span read");
            if (++read > limits.spans()) {
                throw QueryError.execution("the query read more than " + limits.spans() + " spans; shorten the range or add span filters");
            }
            if (!span.traceId().equals(traceId)) {
                flush();
                traceId = span.traceId();
            }
            StoredSpan current = spans.get(span.spanId());
            if (current == null || span.winsOver(current)) {
                bytes += span.payload().length - (current == null ? 0 : current.payload().length);
                spans.put(span.spanId(), span);
            }
            if (spans.size() > limits.traceSpans() || bytes > limits.traceBytes()) {
                throw QueryError.execution("a trace exceeds the query limit of " + limits.traceSpans() + " spans or " + limits.traceBytes()
                    + " bytes");
            }
        }

        void flush() {
            Trace trace = Trace.of(spans.values(), tags, interruption);
            spans.clear();
            bytes = 0;
            if (!trace.spans().isEmpty()) {
                consumer.accept(trace);
            }
        }
    }

    private static void observe(SpanMetric metric, SelectedSpan span, int point, MetricGrid grid) {
        List<SpanLabel> labels = new ArrayList<>();
        metric.groupBy().forEach(attribute -> labels.add(new SpanLabel(attribute.text(), span.value(attribute))));
        if (metric.attribute() == null) {
            grid.cell(labels, point).count();
            return;
        }
        if (!(span.value(metric.attribute()) instanceof TraceValue.Numeric number) || !Double.isFinite(number.sample())) {
            return;
        }
        double value = number.sample();
        if (metric.function() == MetricFunction.HISTOGRAM) {
            labels.add(new SpanLabel(SpanLabel.BUCKET, new TraceValue.Decimal(bucket(value))));
        }
        grid.cell(labels, point).measure(value, metric.function() == MetricFunction.QUANTILE);
    }

    /** The upper bound of the power-of-two bucket a value falls in, as Tempo's histogram_over_time has them. */
    static double bucket(double value) {
        if (value <= 0) {
            return 0;
        }
        int exponent = PortableMath.exponent(value);
        return PortableMath.ldexp(1, exponent - 1) == value ? value : PortableMath.ldexp(1, exponent);
    }

    private static void addSeries(SpanMetric metric, MetricGrid.Row row, SampleTimes times, List<SpanSeries> series) {
        if (metric.function() != MetricFunction.QUANTILE) {
            double seconds = times.seconds();
            addSeries(row.labels(), times, metric.function().isCount(), point -> {
                MetricGrid.Cell cell = row.cells().get((int) point);
                return cell == null ? Double.NaN : metric.function().sample(cell, seconds);
            }, row, series);
            return;
        }
        Map<Integer, double[]> sorted = new HashMap<>();
        row.cells().forEach((point, cell) -> sorted.put(point, cell.sorted()));
        for (double quantile : metric.quantiles()) {
            List<SpanLabel> labels = new ArrayList<>(row.labels());
            labels.add(new SpanLabel(SpanLabel.QUANTILE, new TraceValue.Decimal(quantile)));
            addSeries(labels, times, false, point -> {
                double[] values = sorted.get((int) point);
                return values == null ? Double.NaN : quantile(values, quantile);
            }, row, series);
        }
    }

    private static void addSeries(List<SpanLabel> labels, SampleTimes times, boolean fillsZeros, ToDoubleFunction<Integer> sample,
        MetricGrid.Row row, List<SpanSeries> series) {
        FloatPoints points = new FloatPoints(fillsZeros ? times.count() : row.cells().size());
        for (int point = 0; point < times.count(); point++) {
            double value = fillsZeros && !row.cells().containsKey(point) ? 0 : sample.applyAsDouble(point);
            // JSON holds neither NaN nor infinity.
            if (Double.isFinite(value)) {
                points.add(times.time(point).toEpochMilli(), value);
            }
        }
        if (!points.isEmpty()) {
            series.add(new SpanSeries(labels, points));
        }
    }

    /** Interpolates between the closest ranks of ascending values, as Prometheus' quantile_over_time does. */
    static double quantile(double[] sorted, double quantile) {
        double rank = quantile * (sorted.length - 1);
        int lower = (int) Math.floor(rank);
        int upper = (int) Math.ceil(rank);
        return lower == upper ? sorted[lower] : sorted[lower] * (upper - rank) + sorted[upper] * (rank - lower);
    }
}
