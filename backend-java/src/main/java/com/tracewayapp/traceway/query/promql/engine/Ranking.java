package com.tracewayapp.traceway.query.promql.engine;

import com.tracewayapp.traceway.query.promql.labels.Labels;
import com.tracewayapp.traceway.query.promql.parser.Expr;
import com.tracewayapp.traceway.query.promql.parser.TokenType;
import com.tracewayapp.traceway.query.text.UnstableSort;
import com.tracewayapp.traceway.util.FloatText;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.BiPredicate;

/** The aggregations that pick samples of each group and keep their labels: topk, bottomk, limitk and limit_ratio. */
final class Ranking {
    static final BiPredicate<Sample, Sample> BY_VALUE = (a, b) -> Double.isNaN(a.value()) || a.value() < b.value();
    static final BiPredicate<Sample, Sample> BY_REVERSE_VALUE = (a, b) -> Double.isNaN(a.value()) || a.value() > b.value();

    private static final double MAX_HASH = 0x1p64;

    private final Expr.Aggregate expr;
    private final Annotations annotations;
    private final TokenType op;
    private final int seriesCount;

    Ranking(Expr.Aggregate expr, int seriesCount, Annotations annotations) {
        this.expr = expr;
        this.op = expr.op;
        this.seriesCount = seriesCount;
        this.annotations = annotations;
    }

    static boolean handles(TokenType op) {
        return switch (op) {
            case TOPK, BOTTOMK, LIMITK, LIMIT_RATIO -> true;
            default -> false;
        };
    }

    /** Checks the parameter over all steps; false when no step can have a result. */
    boolean accepts(AggregationParameter param) {
        if (op == TokenType.LIMIT_RATIO) {
            if (param.max() == 0 && param.min() == 0) {
                return false;
            }
            if (param.hasNaN()) {
                throw QueryException.execution("Ratio value is NaN");
            }
            if (param.max() > 1) {
                annotations.add(Annotation.invalidRatio(param.max(), 1, expr.param.range()));
            }
            if (param.min() < -1) {
                annotations.add(Annotation.invalidRatio(param.min(), -1, expr.param.range()));
            }
            return true;
        }
        if (param.max() < 1) {
            return false;
        }
        if (param.hasNaN()) {
            throw QueryException.execution("Parameter value is NaN");
        }
        if (param.min() <= Long.MIN_VALUE) {
            throw QueryException.execution(
                "Scalar value " + FloatText.g(param.min()) + " underflows int64");
        }
        if (param.max() >= Long.MAX_VALUE) {
            throw QueryException.execution(
                "Scalar value " + FloatText.g(param.max()) + " overflows int64");
        }
        return true;
    }

    /** The samples picked from those of one step; {@code groups} names the group of each sample. */
    List<Sample> pick(List<Sample> samples, List<Labels> groups, double param) {
        boolean limit = op == TokenType.LIMITK || op == TokenType.LIMIT_RATIO;
        long k = op == TokenType.LIMIT_RATIO ? 0 : Math.min((long) param, seriesCount);
        double ratio = Math.clamp(param, -1, 1);
        if (op == TokenType.LIMIT_RATIO ? param == 0 : k < 1) {
            return List.of();
        }
        Map<Labels, List<Sample>> heaps = new LinkedHashMap<>();
        for (int i = 0; i < samples.size(); i++) {
            Sample sample = samples.get(i);
            if (!limit && sample.histogram() != null) {
                annotations.add(Annotation.histogramIgnoredInAggregation(op.toString(), expr.range()));
                continue;
            }
            List<Sample> heap = heaps.computeIfAbsent(groups.get(i), g -> new ArrayList<>());
            switch (op) {
                case TOPK -> addRanked(heap, sample, k, BY_VALUE);
                case BOTTOMK -> addRanked(heap, sample, k, BY_REVERSE_VALUE);
                case LIMITK -> {
                    if (heap.size() < k) {
                        Ordering.push(heap, sample, BY_VALUE);
                    }
                }
                default -> {
                    if (isInRatio(ratio, sample.metric())) {
                        Ordering.push(heap, sample, BY_VALUE);
                    }
                }
            }
        }
        List<Sample> picked = new ArrayList<>();
        for (List<Sample> heap : heaps.values()) {
            if (!limit) {
                BiPredicate<Sample, Sample> less = op == TokenType.TOPK ? BY_VALUE : BY_REVERSE_VALUE;
                UnstableSort.sort(heap, (a, b) -> less.test(b, a));
            }
            picked.addAll(heap);
        }
        return picked;
    }

    private static void addRanked(List<Sample> heap, Sample sample, long k, BiPredicate<Sample, Sample> less) {
        if (heap.size() < k) {
            Ordering.push(heap, sample, less);
            return;
        }
        double worst = heap.getFirst().value();
        if (Double.isNaN(worst) ? !Double.isNaN(sample.value()) : less.test(heap.getFirst(), sample)) {
            heap.set(0, sample);
            Ordering.sink(heap, less);
        }
    }

    private static boolean isInRatio(double ratio, Labels metric) {
        double offset = unsignedToDouble(metric.prometheusHash()) / MAX_HASH;
        return ratio >= 0 ? offset < ratio : offset >= 1 + ratio;
    }

    private static double unsignedToDouble(long bits) {
        if (bits >= 0) {
            return bits;
        }
        // Halving keeps the lowest bit so that rounding stays correct.
        return ((bits >>> 1) | (bits & 1)) * 2.0;
    }
}
