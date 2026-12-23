package com.tracewayapp.traceway.queries.promql.engine;

import com.tracewayapp.traceway.queries.promql.histogram.FloatHistogram;
import com.tracewayapp.traceway.queries.promql.histogram.ResetHint;
import com.tracewayapp.traceway.queries.promql.labels.Labels;
import com.tracewayapp.traceway.queries.promql.parser.Expr;
import com.tracewayapp.traceway.queries.promql.parser.PositionRange;
import com.tracewayapp.traceway.queries.promql.parser.TokenType;
import com.tracewayapp.traceway.queries.promql.parser.ValueType;
import java.util.ArrayList;
import java.util.List;

/**
 * Evaluates expressions over a range of times. Every expression, scalars included, evaluates to series with one sample
 * per time that has a result. Times are in milliseconds.
 */
final class Evaluator {
    final QueryContext query;
    final long start;
    final long end;
    final long interval;

    Evaluator(QueryContext query, long start, long end, long interval) {
        this.query = query;
        this.start = start;
        this.end = end;
        this.interval = interval;
    }

    int steps() {
        return (int) ((end - start) / interval) + 1;
    }

    boolean isInstant() {
        return start == end;
    }

    List<Series> eval(Expr expr) {
        query.checkInterruption();
        if (end < start) {
            return new ArrayList<>();
        }
        return switch (expr) {
            case Expr.Paren paren -> eval(paren.expr);
            case Expr.NumberLiteral number -> evalSteps(List.of(), step -> step.emit(number.value));
            case Expr.Unary unary -> evalUnary(unary);
            case Expr.Binary binary -> evalSteps(List.of(binary.left, binary.right), operation(binary));
            case Expr.Aggregate aggregate -> new AggregateEvaluation(this, aggregate).run();
            case Expr.Call call -> evalCall(call);
            case Expr.VectorSelector selector -> selector.smoothed ? evalSmoothed(selector) : evalSelector(selector);
            case Expr.MatrixSelector selector -> evalMatrixSelector(selector);
            case Expr.Subquery subquery -> evalSubquery(subquery);
            case Expr.StepInvariant invariant -> evalInvariant(invariant);
            default -> throw new IllegalStateException("unhandled expression of type: " + expr.getClass().getSimpleName());
        };
    }

    private static Step.Operation operation(Expr.Binary binary) {
        boolean leftScalar = binary.left.type() == ValueType.SCALAR;
        boolean rightScalar = binary.right.type() == ValueType.SCALAR;
        if (leftScalar && rightScalar) {
            return step -> step.emit(BinaryOperation.scalars(binary.op, step.scalar(0), step.scalar(1)));
        }
        if (!leftScalar && !rightScalar) {
            return new VectorPairing(binary);
        }
        BinaryOperation operation = new BinaryOperation(binary);
        return step -> operation.applyScalar(step, leftScalar ? 1 : 0, leftScalar ? 0 : 1, leftScalar);
    }

    /** Evaluates the arguments and runs an operation on their samples at each time. */
    List<Series> evalSteps(List<Expr> arguments, Step.Operation operation) {
        return evalSteps(arguments, operation, query.annotations);
    }

    private List<Series> evalSteps(List<Expr> arguments, Step.Operation operation, Annotations annotations) {
        SampleBudget budget = query.budget;
        int before = budget.current;
        List<List<SeriesCursor>> cursors = new ArrayList<>(arguments.size());
        for (Expr argument : arguments) {
            cursors.add(SeriesCursor.of(argument.type() == ValueType.STRING ? List.of() : eval(argument)));
        }
        int held = budget.current;
        Step step = new Step(query, arguments);
        step.annotations = annotations;
        MatrixBuilder result = new MatrixBuilder(steps());
        for (long time = start; time <= end; time += interval) {
            query.checkInterruption();
            budget.current = held;
            step.time = time;
            step.operands.clear();
            step.out.clear();
            for (List<SeriesCursor> cursor : cursors) {
                step.operands.add(SeriesCursor.gather(cursor, time, budget));
            }
            operation.apply(step);
            int cost = step.out.stream().mapToInt(Sample::sampleCost).sum();
            held += cost;
            budget.add(cost);
            if (isInstant()) {
                return instantResult(step.out, before);
            }
            for (Sample sample : step.out) {
                result.add(sample, time);
            }
        }
        List<Series> matrix = result.build();
        budget.current = before + (int) Series.sampleCost(matrix);
        return matrix;
    }

    /** Keeps the order of the samples, which sort functions decide. */
    private List<Series> instantResult(List<Sample> samples, int before) {
        if (!query.options.delayedNameRemoval()) {
            checkUnique(samples.stream().map(Sample::metric).toList());
        }
        List<Series> matrix = new ArrayList<>(samples.size());
        for (Sample sample : samples) {
            Series series = new Series(sample.metric(), sample.dropName());
            series.add(start, sample.value(), sample.histogram(), 1);
            matrix.add(series);
        }
        query.budget.current = before + (int) Series.sampleCost(matrix);
        return matrix;
    }

    static void checkUnique(List<Labels> metrics) {
        if (metrics.size() > 1 && metrics.stream().distinct().count() < metrics.size()) {
            throw QueryException.execution(QueryContext.DUPLICATE_LABELS);
        }
    }

    private List<Series> evalUnary(Expr.Unary unary) {
        List<Series> matrix = eval(unary.expr);
        if (unary.op != TokenType.SUB) {
            return matrix;
        }
        for (Series series : matrix) {
            series.rename(query.unnamed(series.metric()), true);
            for (int i = 0; i < series.floats().size(); i++) {
                series.floats().set(i, -series.floats().value(i));
            }
            for (int i = 0; i < series.histograms().size(); i++) {
                series.histograms().set(i, series.histograms().value(i).copy().multiply(-1));
            }
        }
        return query.options.delayedNameRemoval() ? matrix : MatrixBuilder.merge(matrix);
    }

    /** Evaluates once and repeats the result for every time. */
    private List<Series> evalInvariant(Expr.StepInvariant invariant) {
        List<Series> matrix = new Evaluator(query, start, start, interval).eval(invariant.expr);
        if (invariant.expr instanceof Expr.MatrixSelector || invariant.expr instanceof Expr.Subquery) {
            return matrix;
        }
        int steps = steps();
        for (Series series : matrix) {
            boolean isFloat = !series.floats().isEmpty();
            double value = isFloat ? series.floats().value(0) : 0;
            FloatHistogram histogram = isFloat ? null : series.histograms().value(0);
            int cost = isFloat ? 1 : HistogramPoints.sampleCost(histogram);
            for (long time = start + interval; time <= end; time += interval) {
                series.add(time, value, histogram, steps);
                query.budget.add(cost);
            }
        }
        return matrix;
    }

    private List<Series> evalCall(Expr.Call call) {
        String name = call.function.name();
        switch (name) {
            case "timestamp", "start_timestamp" -> {
                if (call.args.getFirst() instanceof Expr.VectorSelector selector) {
                    return evalSampleTimes(selector, name.equals("timestamp"));
                }
            }
            case "label_replace" -> {
                return LabelFunctions.replace(this, call);
            }
            case "label_join" -> {
                return LabelFunctions.join(this, call);
            }
            case "info" -> {
                return new InfoJoin(this, call).run();
            }
            case "sort", "sort_desc", "sort_by_label", "sort_by_label_desc" -> {
                if (!isInstant()) {
                    query.annotations.add(Annotation.sortInRangeQuery(call.range()));
                }
            }
            default -> { }
        }
        for (int i = 0; i < call.args.size(); i++) {
            if (call.args.get(i) instanceof Expr.MatrixSelector || call.args.get(i) instanceof Expr.Subquery) {
                return new RangeCallEvaluation(this, call, i).run();
            }
        }
        Step.Operation function = Functions.instant(name);
        Annotations soFar = new Annotations();
        Annotations stepAnnotations = new Annotations();
        // Prometheus adds what all steps so far had to say after each step, which some annotations count.
        List<Series> result = evalSteps(call.args, step -> {
            stepAnnotations.clear();
            function.apply(step);
            soFar.addStep(stepAnnotations);
        }, stepAnnotations);
        query.annotations.addAll(soFar);
        return result;
    }

    private List<Series> evalSelector(Expr.VectorSelector selector) {
        List<Series> matrix = new ArrayList<>();
        for (StoredSeries stored : query.select(selector)) {
            Series series = readSeries(stored, selector.offset / 1_000_000, selector.skipHistogramBuckets);
            if (!series.isEmpty()) {
                matrix.add(series);
            }
        }
        return matrix;
    }

    private Series readSeries(StoredSeries stored, long offset, boolean statsOnly) {
        query.checkInterruption();
        SeriesReader reader = new SeriesReader(stored, query.lookback, statsOnly);
        Series series = new Series(stored.metric(), false);
        int steps = steps();
        for (long time = start; time <= end; time += interval) {
            int i = reader.find(time - offset);
            if (i >= 0) {
                FloatHistogram histogram = reader.histogram(i);
                query.budget.add(histogram == null ? 1 : HistogramPoints.sampleCost(histogram));
                series.add(time, histogram == null ? stored.values()[i] : 0, histogram, steps);
            }
        }
        return series;
    }

    /** The own time of the sample a selector finds, or when the counter behind it started. */
    private List<Series> evalSampleTimes(Expr.VectorSelector selector, boolean ownTime) {
        List<StoredSeries> selected = query.select(selector);
        List<SeriesReader> readers = selected.stream().map(s -> new SeriesReader(s, query.lookback, false)).toList();
        return evalSteps(List.of(), step -> {
            long offset = selector.timestamp == null ? selector.offset / 1_000_000 : step.time - selector.timestamp;
            for (int s = 0; s < readers.size(); s++) {
                int i = readers.get(s).find(step.time - offset);
                if (i < 0) {
                    continue;
                }
                query.budget.add(1);
                StoredSeries stored = selected.get(s);
                if (ownTime) {
                    step.emitUnnamed(stored.metric(), stored.times()[i] / 1000.0);
                } else if (query.options.startTimestamps()) {
                    step.emitUnnamed(stored.metric(), (stored.starts() == null ? 0 : stored.starts()[i]) / 1000.0);
                }
            }
        });
    }

    /** Interpolates between the samples around each time. */
    private List<Series> evalSmoothed(Expr.VectorSelector selector) {
        List<Series> matrix = new ArrayList<>();
        PositionRange position = selector.range();
        for (StoredSeries stored : query.select(selector)) {
            Window window = new Window(SelectedSeries.of(stored, selector.skipHistogramBuckets), false);
            HistogramMath math = new HistogramMath(query.annotations, stored.metric().metricName(), position);
            Series series = new Series(stored.metric(), false);
            for (long time = start; time <= end; time += interval) {
                long at = time - selector.offset / 1_000_000;
                int held = window.sampleCost();
                window.moveTo(at - query.lookback, at + query.lookback, 2 * query.lookback);
                query.budget.add(window.sampleCost() - held);
                if (!window.floats().isEmpty() && !window.histograms().isEmpty()) {
                    query.annotations.add(Annotation.mixedFloatsAndHistograms(stored.metric().metricName(), position));
                } else if (!window.histograms().isEmpty()) {
                    FloatHistogram histogram = histogramAt(window.histograms(), at, math);
                    if (histogram != null) {
                        series.add(time, 0, histogram, steps());
                    }
                } else if (!window.floats().isEmpty() && window.floats().time(0) <= at) {
                    series.add(time, floatAt(window.floats(), at), null, steps());
                }
            }
            if (!series.isEmpty()) {
                matrix.add(series);
            }
        }
        return matrix;
    }

    private static double floatAt(FloatPoints points, long time) {
        int next = points.firstAfter(time - 1);
        if (next == points.size()) {
            return points.value(next - 1);
        }
        if (points.time(next) == time) {
            return points.value(next);
        }
        double before = points.value(next - 1);
        return before + (points.value(next) - before) * (time - points.time(next - 1))
            / (points.time(next) - points.time(next - 1));
    }

    private static FloatHistogram histogramAt(HistogramPoints points, long time, HistogramMath math) {
        int next = points.firstAfter(time - 1);
        if (next < points.size() && points.time(next) == time) {
            return points.value(next).copy();
        }
        if (next == 0) {
            return null;
        }
        FloatHistogram before = points.value(next - 1);
        if (next == points.size()) {
            return before.copy().setHint(ResetHint.UNKNOWN);
        }
        FloatHistogram after = points.value(next);
        if (before.usesCustomBuckets() != after.usesCustomBuckets()) {
            math.noteMixedSchemas();
            return null;
        }
        boolean counter = before.hint() != ResetHint.GAUGE || after.hint() != ResetHint.GAUGE;
        return math.interpolate(before, points.time(next - 1), after, points.time(next), time, counter);
    }

    /** The raw samples of a range, which only an instant query may return. */
    private List<Series> evalMatrixSelector(Expr.MatrixSelector selector) {
        Expr.VectorSelector vector = selector.vector();
        boolean extended = vector.anchored || vector.smoothed;
        long rangeEnd = start - vector.offset / 1_000_000;
        long rangeStart = rangeEnd - selector.range / 1_000_000;
        long from = extended ? rangeStart - query.lookback : rangeStart;
        long to = vector.smoothed ? rangeEnd + query.lookback : rangeEnd;
        List<Series> matrix = new ArrayList<>();
        for (StoredSeries stored : query.select(vector)) {
            query.checkInterruption();
            Window window = new Window(SelectedSeries.of(stored, vector.skipHistogramBuckets),
                extended && query.options.startTimestamps());
            window.moveTo(from, to, to - from);
            query.budget.add(window.sampleCost());
            if (window.isEmpty()) {
                continue;
            }
            FloatPoints floats = window.floats();
            if (extended) {
                if (!window.histograms().isEmpty()) {
                    throw QueryException.execution(
                        (vector.anchored ? "anchored" : "smoothed") + " modifier is not supported with histograms");
                }
                RangeEnds ends = new RangeEnds(floats, rangeStart, rangeEnd, from, vector.smoothed, false);
                if (ends.isEmpty()) {
                    continue;
                }
                floats = ends.extended();
            }
            matrix.add(new Series(stored.metric(), false, floats, window.histograms()));
        }
        return matrix;
    }

    List<Series> evalSubquery(Expr.Subquery subquery) {
        long offset = subquery.offset / 1_000_000;
        long range = subquery.range / 1_000_000;
        long step = subquery.step != 0 ? subquery.step / 1_000_000 : query.options.defaultSubqueryStep().applyAsLong(range);
        long last = subquery.timestamp != null ? start : start + (end - start) / interval * interval;
        // The times of a subquery are multiples of its step, whatever the times of the query around it.
        long first = step * ((start - offset - range) / step);
        if (first <= start - offset - range) {
            first += step;
        }
        if (first != start) {
            SelectorTimes.applyAtModifiers(first, subquery.expr);
        }
        return new Evaluator(query, first, last - offset, step).eval(subquery.expr);
    }
}
