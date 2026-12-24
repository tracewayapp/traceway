package com.tracewayapp.traceway.queries.promql.engine;

import com.tracewayapp.traceway.queries.promql.labels.Labels;
import com.tracewayapp.traceway.queries.promql.labels.LabelsBuilder;
import com.tracewayapp.traceway.queries.promql.parser.Expr;
import com.tracewayapp.traceway.queries.promql.parser.TokenType;
import com.tracewayapp.traceway.queries.promql.parser.VectorMatching.Cardinality;
import com.tracewayapp.traceway.queries.promql.parser.VectorMatching;
import com.tracewayapp.traceway.queries.text.GoStrings;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** A binary operation on two vectors, whose samples pair up by their labels. */
final class VectorPairing implements Step.Operation {
    private record Pair(Labels many, Labels one) {}

    private final TokenType op;
    private final BinaryOperation operation;
    private final VectorMatching matching;
    private final List<String> matchLabels;
    private final Map<Labels, Labels> signatures = new HashMap<>();
    private final Map<Pair, Labels> resultLabels = new HashMap<>();

    VectorPairing(Expr.Binary expr) {
        this.op = expr.op;
        this.operation = new BinaryOperation(expr);
        this.matching = expr.matching;
        List<String> names = new ArrayList<>(matching.labels);
        if (!matching.on) {
            names.addAll(List.of(Labels.METRIC_NAME, Labels.METRIC_TYPE, Labels.METRIC_UNIT));
        }
        this.matchLabels = names;
    }

    /** The labels a sample is paired by. */
    private Labels signature(Sample sample) {
        return signatures.computeIfAbsent(sample.metric(), m -> m.matching(matching.on, matchLabels));
    }

    @Override
    public void apply(Step step) {
        List<Sample> left = step.vector(0);
        List<Sample> right = step.vector(1);
        switch (op) {
            case LAND -> keepBySignature(left, right, true, step.out);
            case LUNLESS -> keepBySignature(left, right, false, step.out);
            case LOR -> {
                step.out.addAll(left);
                keepBySignature(right, left, false, step.out);
            }
            default -> {
                combine(step, left, right);
                operation.report(step.annotations);
            }
        }
    }

    private void keepBySignature(List<Sample> samples, List<Sample> others, boolean present, List<Sample> out) {
        Set<Labels> signaturesOfOthers = new HashSet<>();
        for (Sample other : others) {
            signaturesOfOthers.add(signature(other));
        }
        for (Sample sample : samples) {
            if (signaturesOfOthers.contains(signature(sample)) == present) {
                out.add(sample);
            }
        }
    }

    private void combine(Step step, List<Sample> left, List<Sample> right) {
        if (left.isEmpty() && right.isEmpty()
            || (left.isEmpty() || right.isEmpty()) && matching.fillLeft == null && matching.fillRight == null) {
            return;
        }
        boolean swapped = matching.cardinality == Cardinality.ONE_TO_MANY;
        List<Sample> many = swapped ? right : left;
        List<Sample> one = swapped ? left : right;
        Double fillMany = swapped ? matching.fillRight : matching.fillLeft;
        Double fillOne = swapped ? matching.fillLeft : matching.fillRight;

        Map<Labels, Sample> bySignature = new HashMap<>();
        for (Sample sample : one) {
            Sample earlier = bySignature.put(signature(sample), sample);
            if (earlier != null) {
                throw duplicate(sample, earlier, swapped ? "left" : "right");
            }
        }
        Map<Labels, Set<Labels>> matched = new HashMap<>();
        for (Sample sample : many) {
            Labels signature = signature(sample);
            Sample partner = bySignature.get(signature);
            if (partner == null) {
                if (fillOne == null) {
                    continue;
                }
                partner = Sample.of(signature, fillOne, false);
            }
            emit(step, sample, partner, signature, matched, swapped);
        }
        if (fillMany != null) {
            for (Sample sample : one) {
                Labels signature = signature(sample);
                if (!matched.containsKey(signature)) {
                    emit(step, Sample.of(signature, fillMany, false), sample, signature, matched, swapped);
                }
            }
        }
    }

    private QueryException duplicate(Sample a, Sample b, String side) {
        String first = a.metric().toString();
        String second = b.metric().toString();
        boolean ordered = GoStrings.compare(first, second) <= 0;
        return QueryException.execution("found duplicate series for the match group " + signature(a) + " on the " + side
            + " hand-side of the operation: [" + (ordered ? first : second) + ", " + (ordered ? second : first) + "]"
            + ";many-to-many matching not allowed: matching labels must be unique on one side");
    }

    private void emit(Step step, Sample many, Sample one, Labels signature, Map<Labels, Set<Labels>> matched, boolean swapped) {
        if (swapped) {
            operation.apply(one.value(), one.histogram(), many.value(), many.histogram());
        } else {
            operation.apply(many.value(), many.histogram(), one.value(), one.histogram());
        }
        if (operation.failed) {
            return;
        }
        Labels metric = resultLabels.computeIfAbsent(new Pair(many.metric(), one.metric()), p -> labelsOf(step.query, p));
        Set<Labels> results = matched.computeIfAbsent(signature, s -> new HashSet<>());
        if (matching.cardinality == Cardinality.ONE_TO_ONE) {
            if (!results.isEmpty()) {
                throw QueryException.execution(
                    "multiple matches for labels: many-to-one matching must be explicit (group_left/group_right)");
            }
            results.add(metric);
        } else if (!results.add(metric)) {
            throw QueryException.execution("multiple matches for labels: grouping labels must ensure unique matches");
        }
        if (operation.returnBool) {
            step.out.add(new Sample(metric, step.time, operation.keep ? 1 : 0, null, true));
        } else if (operation.keep) {
            step.out.add(new Sample(metric, step.time, operation.value, operation.histogram, false));
        }
    }

    private Labels labelsOf(QueryContext query, Pair pair) {
        LabelsBuilder labels = new LabelsBuilder(pair.many());
        if (operation.changesMetric() || operation.returnBool && !query.options.delayedNameRemoval()) {
            labels.delete(List.of(Labels.METRIC_NAME, Labels.METRIC_TYPE, Labels.METRIC_UNIT));
        }
        if (matching.cardinality == Cardinality.ONE_TO_ONE) {
            if (matching.on) {
                labels.keep(matching.labels);
            } else {
                labels.delete(matching.labels);
            }
        }
        for (String name : matching.include) {
            labels.set(name, pair.one().get(name));
        }
        return labels.build();
    }
}
