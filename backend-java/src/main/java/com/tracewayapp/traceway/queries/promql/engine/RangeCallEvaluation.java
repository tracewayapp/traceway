package com.tracewayapp.traceway.queries.promql.engine;

import com.tracewayapp.traceway.queries.promql.labels.Labels;
import com.tracewayapp.traceway.queries.promql.parser.Expr;
import java.util.ArrayList;
import java.util.BitSet;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;

/** Evaluates a function of a range selector or subquery over all steps, one series after the other. */
final class RangeCallEvaluation {
    private static final Set<String> ANCHORED = new TreeSet<>(Set.of("changes", "delta", "increase", "rate", "resets"));
    private static final Set<String> SMOOTHED = new TreeSet<>(Set.of("delta", "increase", "rate"));
    private static final Set<String> USING_START_TIMES = Set.of("rate", "irate", "increase", "resets");

    private final Evaluator evaluator;
    private final QueryContext query;
    private final Expr.Call call;
    private final int rangeArgument;
    private final String name;

    RangeCallEvaluation(Evaluator evaluator, Expr.Call call, int rangeArgument) {
        this.evaluator = evaluator;
        this.query = evaluator.query;
        this.call = call;
        this.rangeArgument = rangeArgument;
        this.name = call.function.name();
    }

    List<Series> run() {
        if (!(call.args.get(rangeArgument) instanceof Expr.Subquery subquery)) {
            List<FloatPoints> scalars = scalars();
            Expr.MatrixSelector selector = (Expr.MatrixSelector) call.args.get(rangeArgument);
            checkModifiers(selector.vector());
            return run(RangeArgument.of(selector, query.select(selector.vector())), scalars);
        }
        List<Series> matrix = evaluator.evalSubquery(subquery);
        int cost = (int) Series.sampleCost(matrix);
        List<Series> result = run(RangeArgument.of(subquery, matrix, evaluator.start), scalars());
        query.budget.current -= cost;
        return result;
    }

    private void checkModifiers(Expr.VectorSelector selector) {
        Set<String> safe = selector.anchored ? ANCHORED : SMOOTHED;
        if ((selector.anchored || selector.smoothed) && !safe.contains(name)) {
            throw QueryException.execution((selector.anchored ? "anchored" : "smoothed")
                + " modifier can only be used with: " + String.join(", ", safe) + " - not with " + name);
        }
    }

    /** The other arguments, which are scalars. */
    private List<FloatPoints> scalars() {
        List<FloatPoints> scalars = new ArrayList<>();
        for (int i = 0; i < call.args.size(); i++) {
            if (i != rangeArgument) {
                scalars.add(evaluator.eval(call.args.get(i)).getFirst().floats());
            }
        }
        return scalars;
    }

    private List<Series> run(RangeArgument argument, List<FloatPoints> scalars) {
        RangeCall.Function function = Functions.range(name);
        SampleBudget budget = query.budget;
        boolean dropName = !name.equals("last_over_time") && !name.equals("first_over_time");
        boolean withStarts = query.options.startTimestamps() && USING_START_TIMES.contains(name);
        List<Series> matrix = new ArrayList<>();
        int held = 0;
        for (SelectedSeries selected : argument.series()) {
            query.checkInterruption();
            budget.current -= held;
            boolean dropsName = dropName || selected.dropName();
            Series series = new Series(dropsName ? query.unnamed(selected.metric()) : selected.metric(), dropsName);
            held = run(function, argument, scalars, new Window(selected, withStarts), series);
            int cost = series.sampleCost();
            if (cost > 0) {
                budget.add(cost);
                matrix.add(series);
            }
            if (name.equals("rate") || name.equals("increase")) {
                noteNonCounter(selected.metric(), series);
            }
        }
        budget.current -= held;
        if (name.equals("absent_over_time")) {
            return absences(matrix);
        }
        return query.options.delayedNameRemoval() ? matrix : MatrixBuilder.merge(matrix);
    }

    /** Computes the result of one series and returns how many samples its last window holds. */
    private int run(
        RangeCall.Function function, RangeArgument argument, List<FloatPoints> scalars, Window window, Series result
    ) {
        RangeCall rangeCall = new RangeCall(query, call, argument);
        rangeCall.metric = window.metric();
        long offset = argument.offset() / 1_000_000;
        long range = argument.range() / 1_000_000;
        long before = argument.anchored() || argument.smoothed() ? query.lookback : 0;
        long after = argument.smoothed() ? query.lookback : 0;
        long reach = range + before + after;
        int step = 0;
        for (long time = evaluator.start; time <= evaluator.end; time += evaluator.interval, step++) {
            for (int i = 0; i < rangeCall.scalars.length; i++) {
                rangeCall.scalars[i] = scalars.get(i).value(step);
            }
            if (step == 0 || !argument.fixed()) {
                int held = window.sampleCost();
                long rangeEnd = time - offset;
                window.moveTo(rangeEnd - range - before, rangeEnd + after,
                    step == 0 ? reach : Math.min(reach, evaluator.interval));
                query.budget.add(window.sampleCost() - held);
            }
            if (window.isEmpty()) {
                continue;
            }
            rangeCall.time = time;
            rangeCall.floats = window.floats();
            rangeCall.histograms = window.histograms();
            rangeCall.hasResult = false;
            function.apply(rangeCall);
            if (rangeCall.hasResult) {
                result.add(time, rangeCall.value, rangeCall.histogram, evaluator.steps());
            }
        }
        return window.sampleCost();
    }

    private void noteNonCounter(Labels metric, Series result) {
        String metricName = metric.metricName();
        if (metricName.isEmpty() || result.floats().isEmpty()) {
            return;
        }
        if (query.options.typeAndUnitLabels()) {
            String type = metric.get("__type__");
            if (!type.equals("counter") && !type.equals("histogram")) {
                query.annotations.add(Annotation.possiblyNoCounterType(metricName, type, call.args.getFirst().range()));
            }
        } else if (!metricName.endsWith("_total") && !metricName.endsWith("_sum")
            && !metricName.endsWith("_count") && !metricName.endsWith("_bucket")) {
            query.annotations.add(Annotation.possiblyNoCounter(metricName, call.args.getFirst().range()));
        }
    }

    /** One series with a sample wherever none of the series has one. */
    private List<Series> absences(List<Series> matrix) {
        int steps = evaluator.steps();
        BitSet found = new BitSet(steps);
        for (Series series : matrix) {
            for (int i = 0; i < series.floats().size(); i++) {
                found.set((int) ((series.floats().time(i) - evaluator.start) / evaluator.interval));
            }
        }
        if (!matrix.isEmpty() && found.cardinality() == steps) {
            return new ArrayList<>();
        }
        Series absent = new Series(Functions.absentLabels(call.args.getFirst()), true);
        for (int step = found.nextClearBit(0); step < steps; step = found.nextClearBit(step + 1)) {
            absent.add(evaluator.start + step * evaluator.interval, 1, null, steps);
        }
        return new ArrayList<>(List.of(absent));
    }
}
