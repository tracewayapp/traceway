package com.tracewayapp.traceway.queries.logquery;

import com.tracewayapp.traceway.queries.DeepStack;
import com.tracewayapp.traceway.queries.QueryError;
import com.tracewayapp.traceway.queries.promql.engine.Annotations;
import com.tracewayapp.traceway.queries.promql.engine.Engine;
import com.tracewayapp.traceway.queries.promql.engine.Interruption;
import com.tracewayapp.traceway.queries.promql.engine.QueryValue;
import com.tracewayapp.traceway.queries.promql.engine.Sample;
import com.tracewayapp.traceway.queries.promql.engine.Series;
import com.tracewayapp.traceway.queries.promql.labels.Labels;
import com.tracewayapp.traceway.queries.promql.labels.LabelsBuilder;
import com.tracewayapp.traceway.queries.promql.labels.Matcher;
import com.tracewayapp.traceway.queries.promquery.PromResult;
import com.tracewayapp.traceway.queries.promquery.PromqlRun;
import com.tracewayapp.traceway.queries.text.GoDuration;
import com.tracewayapp.traceway.queries.text.GoFloat;
import com.tracewayapp.traceway.queries.text.GoStrings;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.function.Function;
import java.util.function.Predicate;

/** Runs LogQL queries and lookups against a {@link LogStore}. */
final class LogEngine {
    /** A range aggregation's samples sit exactly at the evaluation times; a step without lines has none and stays empty. */
    private static final long LOOKBACK = 1;
    private static final Set<String> BOOLEANS =
        Set.of("1", "t", "T", "TRUE", "true", "True", "0", "f", "F", "FALSE", "false", "False");

    private final LogStore store;
    private final LogLimits limits;

    LogEngine(LogStore store, LogLimits limits) {
        this.store = store;
        this.limits = limits;
    }

    /** JSON lines nest up to 10,000 levels deep, so every evaluation gets a large stack. */
    private static <T> T evaluate(Interruption outer, Function<Interruption, T> work) {
        Interruption interruption = outer == null ? Interruption.after(LogQuery.TIMEOUT) : outer.within(LogQuery.TIMEOUT);
        return DeepStack.call(() -> LogErrors.reporting(interruption, () -> work.apply(interruption)));
    }

    LogsResult search(LogsRequest request) {
        return evaluate(request.interruption(), interruption -> new LogSearch(store, limits, request, interruption).run());
    }

    LogMetrics measure(MetricRequest request) {
        return evaluate(request.interruption(), interruption -> measure(request, interruption));
    }

    private LogMetrics measure(MetricRequest request, Interruption interruption) {
        boolean isInstant = request.step() == null || request.step().isZero();
        long step = isInstant ? 0 : request.step().toMillis();
        long end = request.end().toEpochMilli();
        long start = isInstant ? end : request.start().toEpochMilli();
        if (!isInstant && (step < 1 || request.end().isBefore(request.start())
            || Duration.between(request.start(), request.end()).compareTo(LogQuery.MAX_RANGE) > 0)) {
            throw QueryError.badData("invalid LogQL time range or step");
        }
        if (step > 0 && (end - start) / step >= LogQuery.MAX_POINTS_PER_SERIES) {
            throw QueryError.badData("exceeded maximum resolution of " + LogQuery.MAX_POINTS_PER_SERIES + " points per timeseries");
        }
        long[] times = new long[isInstant ? 1 : (int) ((end - start) / step) + 1];
        for (int i = 0; i < times.length; i++) {
            times[i] = start + i * step;
        }
        MetricEvaluator source = new MetricEvaluator(store, limits, request, times, interruption);
        Engine.Result result = PromqlRun.execute(request.query().expr(), start, end, step, LOOKBACK, source, interruption);
        Annotations.Messages messages = result.annotations().messages(request.text(), 10, 10);
        PromResult answer = new PromResult(withoutNames(result.value()), messages.warnings(), messages.infos(), Duration.ZERO);
        return new LogMetrics(answer, source.stats());
    }

    /** Takes the name of its placeholder off the series a bare range aggregation returns. */
    private static QueryValue withoutNames(QueryValue value) {
        return switch (value) {
            case QueryValue.Matrix(List<Series> series) -> new QueryValue.Matrix(series.stream()
                .map(one -> new Series(withoutName(one.metric()), false, one.floats(), one.histograms())).toList());
            case QueryValue.Vector(List<Sample> samples) -> new QueryValue.Vector(samples.stream()
                .map(one -> new Sample(withoutName(one.metric()), one.time(), one.value(), one.histogram(), false)).toList());
            default -> value;
        };
    }

    private static Labels withoutName(Labels labels) {
        return new LabelsBuilder(labels).delete(Labels.METRIC_NAME).build();
    }

    private <T> T lookUp(LogLookup lookup, boolean detectFields, Function<List<LineLabels>, T> answer) {
        return evaluate(lookup.interruption(), interruption ->
            answer.apply(new LogSample(store, limits, lookup, detectFields, interruption).read()));
    }

    List<String> labelNames(LogLookup lookup) {
        return lookUp(lookup, false, lines -> {
            Set<String> names = new TreeSet<>(GoStrings::compare);
            for (LineLabels line : lines) {
                line.entries().forEach((name, entry) -> {
                    // Grafana groups log volume by the level.
                    if (entry.kind() == LineLabels.Kind.STREAM || name.equals(LineLabels.DETECTED_LEVEL)) {
                        names.add(name);
                    }
                });
            }
            return List.copyOf(names);
        });
    }

    List<String> labelValues(LogLookup lookup, String name) {
        return lookUp(lookup, false, lines -> {
            Set<String> values = new TreeSet<>(GoStrings::compare);
            for (LineLabels line : lines) {
                if (line.has(name)) {
                    values.add(line.get(name));
                }
            }
            return List.copyOf(values);
        });
    }

    List<Labels> series(LogLookup lookup) {
        return lookUp(lookup, false, lines -> {
            Set<Labels> streams = new TreeSet<>();
            for (LineLabels line : lines) {
                streams.add(line.ofKind(LineLabels.Kind.STREAM));
            }
            return List.copyOf(streams);
        });
    }

    List<DetectedField> detectedFields(LogLookup lookup) {
        return lookUp(lookup, true, lines -> {
            Map<String, Set<String>> values = new TreeMap<>(GoStrings::compare);
            for (LineLabels line : lines) {
                line.entries().forEach((name, entry) -> {
                    if (entry.kind() != LineLabels.Kind.STREAM && !LineLabels.isReserved(name)) {
                        values.computeIfAbsent(name, _ -> new TreeSet<>()).add(entry.value());
                    }
                });
            }
            List<DetectedField> fields = new ArrayList<>();
            values.forEach((name, found) -> fields.add(new DetectedField(name, type(found), found.size())));
            return fields;
        });
    }

    private static String type(Set<String> values) {
        Map<String, Predicate<String>> types = Map.of(
            "int", value -> GoStrings.tryParseLong(value) != null,
            "float", value -> GoFloat.tryParse(value) != null,
            "boolean", BOOLEANS::contains,
            "duration", value -> GoDuration.tryParse(value) != null);
        for (String type : List.of("int", "float", "boolean", "duration")) {
            if (values.stream().allMatch(types.get(type))) {
                return type;
            }
        }
        return "string";
    }

    /** Matchers SQL cannot apply are left out, so the estimate can be high. */
    IndexStats estimate(LogLookup lookup) {
        Duration range = Duration.between(lookup.start(), lookup.end());
        if (!range.isPositive()) {
            return new IndexStats(0, 0, 0, 0);
        }
        List<List<LogCondition>> alternatives = lookup.selectors().stream()
            .map(selector -> QueryPlan.of(new LogExpr(selector, List.of(), null, List.of())).conditions()).toList();
        LogFilter filter = new LogFilter(lookup.projectId(), lookup.start().minusNanos(1), lookup.end().minusNanos(1),
            List.of(), alternatives, List.of(), List.of());
        long origin = Math.addExact(Math.multiplyExact(filter.after().getEpochSecond(), GoDuration.SECOND), filter.after().getNano());
        LogCount count = new LogCount(filter, origin, range.toNanos(), List.of(LogField.SERVICE), limits.lines() + 1L,
            limits.countRows() + 1, limits.resultBytes());
        return evaluate(lookup.interruption(), interruption -> estimate(count, interruption));
    }

    private IndexStats estimate(LogCount count, Interruption interruption) {
        List<LogCount.Row> rows;
        try {
            rows = store.count(count, interruption);
        } catch (LogCount.TooWideException e) {
            throw QueryError.execution("index stats exceed the group size budget; narrow the selector");
        }
        if (rows.size() > limits.countRows()) {
            throw QueryError.execution("index stats exceed " + limits.countRows() + " service groups; narrow the selector");
        }
        // An empty service and one named unknown_service are the same stream.
        long streams = rows.stream().map(row -> LogField.SERVICE.label(row.values().getFirst())).distinct().count();
        long lines = rows.stream().mapToLong(LogCount.Row::lines).sum();
        long bytes = rows.stream().mapToLong(LogCount.Row::bytes).sum();
        if (lines > limits.lines()) {
            throw QueryError.execution("index stats exceed " + limits.lines() + " log lines; narrow the selector or shorten the range");
        }
        return new IndexStats(streams, streams, bytes, lines);
    }
}
