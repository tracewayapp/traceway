package com.tracewayapp.traceway.query.promql.engine;

import com.tracewayapp.traceway.query.promql.histogram.FloatHistogram;
import com.tracewayapp.traceway.query.promql.labels.Labels;
import com.tracewayapp.traceway.query.promql.labels.LabelsBuilder;
import com.tracewayapp.traceway.query.promql.labels.Matcher;
import com.tracewayapp.traceway.query.promql.parser.Expr;
import com.tracewayapp.traceway.query.text.UnstableSort;
import com.tracewayapp.traceway.util.PortableMath;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.BiPredicate;
import java.util.function.DoubleUnaryOperator;

/** The functions of PromQL by name, except those the evaluator handles itself. */
final class Functions {
    private static final Map<String, Step.Operation> INSTANT = new HashMap<>();
    private static final Map<String, RangeCall.Function> RANGE = new HashMap<>();

    static {
        INSTANT.put("abs", ofFloats(Math::abs));
        INSTANT.put("ceil", ofFloats(Math::ceil));
        INSTANT.put("floor", ofFloats(Math::floor));
        INSTANT.put("sqrt", ofFloats(Math::sqrt));
        INSTANT.put("exp", ofFloats(PortableMath::exp));
        INSTANT.put("ln", ofFloats(PortableMath::log));
        INSTANT.put("log2", ofFloats(PortableMath::log2));
        INSTANT.put("log10", ofFloats(PortableMath::log10));
        INSTANT.put("sin", ofFloats(PortableMath::sin));
        INSTANT.put("cos", ofFloats(PortableMath::cos));
        INSTANT.put("tan", ofFloats(PortableMath::tan));
        INSTANT.put("asin", ofFloats(PortableMath::asin));
        INSTANT.put("acos", ofFloats(PortableMath::acos));
        INSTANT.put("atan", ofFloats(PortableMath::atan));
        INSTANT.put("sinh", ofFloats(PortableMath::sinh));
        INSTANT.put("cosh", ofFloats(PortableMath::cosh));
        INSTANT.put("tanh", ofFloats(PortableMath::tanh));
        INSTANT.put("asinh", ofFloats(PortableMath::asinh));
        INSTANT.put("acosh", ofFloats(PortableMath::acosh));
        INSTANT.put("atanh", ofFloats(PortableMath::atanh));
        INSTANT.put("rad", ofFloats(v -> v * (Math.PI / 180)));
        INSTANT.put("deg", ofFloats(v -> v * (180 / Math.PI)));
        INSTANT.put("sgn", ofFloats(v -> v < 0 ? -1 : v > 0 ? 1 : v));
        INSTANT.put("round", Functions::round);
        INSTANT.put("clamp", step -> clamp(step, step.scalar(1), step.scalar(2)));
        INSTANT.put("clamp_min", step -> clamp(step, step.scalar(1), Double.POSITIVE_INFINITY));
        INSTANT.put("clamp_max", step -> clamp(step, Double.NEGATIVE_INFINITY, step.scalar(1)));

        INSTANT.put("pi", step -> step.emit(Math.PI));
        INSTANT.put("time", step -> step.emit(step.time / 1000.0));
        INSTANT.put("vector", step -> step.emit(step.scalar(0)));
        INSTANT.put("scalar", Functions::scalar);
        INSTANT.put("max_of", step -> step.emit(PortableMath.max(step.scalar(0), step.scalar(1))));
        INSTANT.put("min_of", step -> step.emit(PortableMath.min(step.scalar(0), step.scalar(1))));
        INSTANT.put("absent", Functions::absent);
        INSTANT.put("timestamp", step ->
            step.vector(0).forEach(sample -> step.emitUnnamed(sample.metric(), sample.time() / 1000.0)));
        // Only a selector knows when its series started, and the evaluator handles that call.
        INSTANT.put("start_timestamp", step -> { });

        INSTANT.put("sort", step -> sort(step, Ranking.BY_REVERSE_VALUE));
        INSTANT.put("sort_desc", step -> sort(step, Ranking.BY_VALUE));
        INSTANT.put("sort_by_label", step -> sortByLabel(step, false));
        INSTANT.put("sort_by_label_desc", step -> sortByLabel(step, true));

        INSTANT.put("days_in_month", Dates.function(t -> t.date().lengthOfMonth()));
        INSTANT.put("day_of_month", Dates.function(t -> t.date().getDayOfMonth()));
        INSTANT.put("day_of_week", Dates.function(t -> t.date().getDayOfWeek().getValue() % 7));
        INSTANT.put("day_of_year", Dates.function(t -> t.date().getDayOfYear()));
        INSTANT.put("month", Dates.function(t -> t.date().getMonthValue()));
        INSTANT.put("year", Dates.function(Dates::year));
        INSTANT.put("hour", Dates.function(t -> t.secondOfDay() / 3600));
        INSTANT.put("minute", Dates.function(t -> t.secondOfDay() % 3600 / 60));

        INSTANT.put("histogram_count", HistogramFunctions.ofEach(FloatHistogram::count));
        INSTANT.put("histogram_sum", HistogramFunctions.ofEach(FloatHistogram::sum));
        INSTANT.put("histogram_avg", HistogramFunctions.ofEach(h -> h.sum() / h.count()));
        INSTANT.put("histogram_stdvar", HistogramFunctions.ofEach(HistogramFunctions::variance));
        INSTANT.put("histogram_stddev", HistogramFunctions.ofEach(h -> Math.sqrt(HistogramFunctions.variance(h))));
        INSTANT.put("histogram_quantile", HistogramFunctions::quantile);
        INSTANT.put("histogram_quantiles", HistogramFunctions::quantiles);
        INSTANT.put("histogram_fraction", HistogramFunctions::fraction);

        RANGE.put("rate", Rates::rate);
        RANGE.put("increase", Rates::increase);
        RANGE.put("delta", Rates::delta);
        RANGE.put("irate", call -> Rates.instant(call, true));
        RANGE.put("idelta", call -> Rates.instant(call, false));
        RANGE.put("resets", OverTime::resets);
        RANGE.put("changes", OverTime::changes);
        RANGE.put("deriv", OverTime::derivative);
        RANGE.put("predict_linear", OverTime::predictLinear);
        RANGE.put("double_exponential_smoothing", OverTime::smooth);
        RANGE.put("integral", OverTime::integral);
        RANGE.put("avg_over_time", OverTime::average);
        RANGE.put("sum_over_time", OverTime::sum);
        RANGE.put("count_over_time", OverTime::count);
        RANGE.put("min_over_time", OverTime.best((value, best) -> value < best, false));
        RANGE.put("max_over_time", OverTime.best((value, best) -> value > best, false));
        RANGE.put("ts_of_min_over_time", OverTime.best((value, best) -> value <= best, true));
        RANGE.put("ts_of_max_over_time", OverTime.best((value, best) -> value >= best, true));
        RANGE.put("first_over_time", OverTime::first);
        RANGE.put("last_over_time", OverTime::last);
        RANGE.put("ts_of_first_over_time", OverTime::timeOfFirst);
        RANGE.put("ts_of_last_over_time", OverTime::timeOfLast);
        RANGE.put("quantile_over_time", OverTime::quantile);
        RANGE.put("mad_over_time", OverTime::medianDeviation);
        RANGE.put("stddev_over_time", call -> OverTime.variance(call, true));
        RANGE.put("stdvar_over_time", call -> OverTime.variance(call, false));
        RANGE.put("present_over_time", OverTime::present);
        // The evaluator turns the times at which no series had samples into the result.
        RANGE.put("absent_over_time", OverTime::present);
    }

    private Functions() {}

    static Step.Operation instant(String name) {
        return INSTANT.get(name);
    }

    static RangeCall.Function range(String name) {
        return RANGE.get(name);
    }

    private static Step.Operation ofFloats(DoubleUnaryOperator function) {
        return step -> applyToFloats(step, function);
    }

    private static void applyToFloats(Step step, DoubleUnaryOperator function) {
        for (Sample sample : step.vector(0)) {
            if (sample.histogram() == null) {
                step.emitUnnamed(sample.metric(), function.applyAsDouble(sample.value()));
            }
        }
    }

    private static void round(Step step) {
        double inverse = 1.0 / (step.operands.size() > 1 ? step.scalar(1) : 1);
        applyToFloats(step, v -> Math.floor(v * inverse + 0.5) / inverse);
    }

    private static void clamp(Step step, double min, double max) {
        if (!(max < min)) {
            applyToFloats(step, v -> PortableMath.max(min, PortableMath.min(max, v)));
        }
    }

    private static void scalar(Step step) {
        double value = Double.NaN;
        boolean found = false;
        for (Sample sample : step.vector(0)) {
            if (sample.histogram() == null) {
                if (found) {
                    step.emit(Double.NaN);
                    return;
                }
                found = true;
                value = sample.value();
            }
        }
        step.emit(value);
    }

    private static void absent(Step step) {
        if (step.vector(0).isEmpty()) {
            step.out.add(new Sample(absentLabels(step.arguments.getFirst()), step.time, 1, null, false));
        }
    }

    /** The labels an absent series would have, as far as a selector names them with a single equality. */
    static Labels absentLabels(Expr expr) {
        List<Matcher> matchers = switch (expr) {
            case Expr.VectorSelector v -> v.matchers;
            case Expr.MatrixSelector m -> m.vector().matchers;
            default -> List.of();
        };
        LabelsBuilder labels = new LabelsBuilder(Labels.EMPTY);
        Set<String> seen = new HashSet<>();
        for (Matcher matcher : matchers) {
            if (Labels.isMetadata(matcher.name())) {
                continue;
            }
            if (matcher.type() == Matcher.Type.EQUAL && seen.add(matcher.name())) {
                labels.set(matcher.name(), matcher.value());
            } else {
                labels.delete(matcher.name());
            }
        }
        return labels.build();
    }

    /** Sorts from the last sample of an order to the first, which puts NaN at the end. */
    private static void sort(Step step, BiPredicate<Sample, Sample> less) {
        List<Sample> floats = new ArrayList<>(step.vector(0));
        floats.removeIf(sample -> sample.histogram() != null);
        UnstableSort.sort(floats, (a, b) -> less.test(b, a));
        step.out.addAll(floats);
    }

    private static void sortByLabel(Step step, boolean descending) {
        Comparator<Sample> order = (a, b) -> {
            for (int i = 1; i < step.arguments.size(); i++) {
                String left = a.metric().get(step.string(i));
                String right = b.metric().get(step.string(i));
                if (!left.equals(right)) {
                    return NaturalOrder.precedes(left, right) ? -1 : 1;
                }
            }
            return a.metric().compareTo(b.metric());
        };
        List<Sample> sorted = new ArrayList<>(step.vector(0));
        UnstableSort.sort(sorted, (a, b) -> (descending ? -order.compare(a, b) : order.compare(a, b)) < 0);
        step.out.addAll(sorted);
    }
}
