package com.tracewayapp.traceway.queries.tracequery;

import com.tracewayapp.traceway.queries.promql.engine.Interruption;
import com.tracewayapp.traceway.queries.tracequery.FieldExpr.Aggregate;
import com.tracewayapp.traceway.queries.tracequery.FieldExpr.Binary;
import com.tracewayapp.traceway.queries.tracequery.FieldExpr.Literal;
import com.tracewayapp.traceway.queries.tracequery.FieldExpr.Reference;
import com.tracewayapp.traceway.queries.tracequery.FieldExpr.Unary;
import com.tracewayapp.traceway.queries.tracequery.TraceValue.Elapsed;
import com.tracewayapp.traceway.queries.tracequery.TraceValue.Int;
import com.tracewayapp.traceway.queries.tracequery.TraceValue.Numeric;
import java.math.BigInteger;
import java.util.ArrayList;
import java.util.BitSet;
import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.function.Predicate;

/** Runs pipelines on the spans of a trace. A spanset is a list of spans in the order they start. */
final class Selector {
    private static final BigInteger MIN_LONG = BigInteger.valueOf(Long.MIN_VALUE);
    private static final BigInteger MAX_LONG = BigInteger.valueOf(Long.MAX_VALUE);

    private final Interruption interruption;

    Selector(Interruption interruption) {
        this.interruption = interruption;
    }

    /** The spansets a pipeline leaves. No span is in two of them. */
    List<List<SelectedSpan>> select(Pipeline pipeline, List<SelectedSpan> spans) {
        List<List<SelectedSpan>> sets = List.of(spans);
        for (Pipeline.Stage stage : pipeline.stages()) {
            if (sets.isEmpty()) {
                return sets;
            }
            sets = run(stage, sets);
        }
        return sets;
    }

    private List<List<SelectedSpan>> run(Pipeline.Stage stage, List<List<SelectedSpan>> sets) {
        return switch (stage) {
            case Pipeline.Selection(SpansetExpr expr) -> sets.stream().map(set -> select(expr, set)).filter(set -> !set.isEmpty()).toList();
            case Pipeline.Having(String operator, FieldExpr left, FieldExpr right) -> sets.stream()
                .filter(set -> ValueMath.matches(operator, reduce(left, set), reduce(right, set), null)).toList();
            case Pipeline.GroupBy(FieldExpr expr) -> {
                List<List<SelectedSpan>> groups = new ArrayList<>();
                sets.forEach(set -> groups.addAll(group(expr, set)));
                yield groups;
            }
            case Pipeline.Listing _ -> sets;
            case Pipeline.Coalesce _ -> List.of(union(sets));
        };
    }

    private Collection<List<SelectedSpan>> group(FieldExpr expr, List<SelectedSpan> set) {
        Map<String, List<SelectedSpan>> groups = new LinkedHashMap<>();
        for (SelectedSpan span : set) {
            interruption.check("span grouping");
            groups.computeIfAbsent(span.evaluate(expr).key(), _ -> new ArrayList<>()).add(span);
        }
        return groups.values();
    }

    private TraceValue reduce(FieldExpr expr, List<SelectedSpan> set) {
        return switch (expr) {
            case Aggregate(String function, FieldExpr operand) -> aggregate(function, operand, set);
            case Literal(TraceValue value) -> value;
            case Unary(_, FieldExpr operand) -> ValueMath.compute("*", reduce(operand, set), new Int(-1));
            case Binary binary -> ValueMath.compute(binary.operator(), reduce(binary.left(), set), reduce(binary.right(), set));
            case Reference _ -> TraceValue.MISSING;
        };
    }

    private TraceValue aggregate(String function, FieldExpr operand, List<SelectedSpan> set) {
        if (function.equals("count")) {
            return new Int(set.size());
        }
        List<Numeric> values = new ArrayList<>(set.size());
        for (SelectedSpan span : set) {
            interruption.check("span aggregation");
            if (span.evaluate(operand) instanceof Numeric number) {
                values.add(number);
            }
        }
        if (values.isEmpty()) {
            return TraceValue.MISSING;
        }
        return switch (function) {
            case "min" -> extreme("<", values);
            case "max" -> extreme(">", values);
            case "avg" -> average(values);
            default -> sum(values);
        };
    }

    private static TraceValue extreme(String operator, List<Numeric> values) {
        return values.stream().reduce((best, value) -> ValueMath.matches(operator, value, best, null) ? value : best).orElseThrow();
    }

    private static boolean areDurations(List<Numeric> values) {
        return values.stream().allMatch(Elapsed.class::isInstance);
    }

    private static TraceValue average(List<Numeric> values) {
        double mean = 0;
        for (int i = 0; i < values.size(); i++) {
            mean = ValueMath.updatedMean(mean, values.get(i).asDouble(), i + 1);
        }
        return areDurations(values) ? new Elapsed((long) mean) : new TraceValue.Decimal(mean);
    }

    private static TraceValue sum(List<Numeric> values) {
        boolean areDurations = areDurations(values);
        if (!areDurations && !values.stream().allMatch(Int.class::isInstance)) {
            return new TraceValue.Decimal(values.stream().mapToDouble(Numeric::asDouble).reduce(0, Double::sum));
        }
        // Exact, so that whether the total fits does not depend on the order of the spans.
        BigInteger total = values.stream().map(value -> BigInteger.valueOf(value instanceof Elapsed(long nanos) ? nanos : ((Int) value).value()))
            .reduce(BigInteger.ZERO, BigInteger::add);
        if (total.compareTo(MIN_LONG) < 0 || total.compareTo(MAX_LONG) > 0) {
            return TraceValue.MISSING;
        }
        return areDurations ? new Elapsed(total.longValue()) : new Int(total.longValue());
    }

    private List<SelectedSpan> select(SpansetExpr expr, List<SelectedSpan> set) {
        return switch (expr) {
            case SpansetExpr.Filter filter -> {
                List<SelectedSpan> matches = new ArrayList<>();
                for (SelectedSpan span : set) {
                    interruption.check("span filtering");
                    SelectedSpan match = span.matching(filter);
                    if (match != null) {
                        matches.add(match);
                    }
                }
                yield matches;
            }
            case SpansetExpr.Nested(Pipeline pipeline) -> union(select(pipeline, set));
            case SpansetExpr.Combined(String operator, SpansetExpr left, SpansetExpr right) ->
                combine(operator, select(left, set), select(right, set));
        };
    }

    private List<SelectedSpan> combine(String operator, List<SelectedSpan> left, List<SelectedSpan> right) {
        return switch (operator) {
            case "||" -> union(List.of(left, right));
            case "&&" -> left.isEmpty() || right.isEmpty() ? List.of() : union(List.of(left, right));
            default -> relate(operator, left, right);
        };
    }

    /** The spans of every list once each, in the order of the trace. */
    private static List<SelectedSpan> union(List<List<SelectedSpan>> lists) {
        if (lists.size() == 1) {
            return lists.getFirst();
        }
        Map<Integer, SelectedSpan> byOrder = new TreeMap<>();
        lists.forEach(list -> list.forEach(span -> byOrder.merge(span.order(), span, SelectedSpan::mergedWith)));
        return new ArrayList<>(byOrder.values());
    }

    /**
     * The spans of the right side that stand in the relation to one of the left side. A negated operator selects those that do
     * not, one with an ampersand the spans of both sides that take part.
     */
    private List<SelectedSpan> relate(String operator, List<SelectedSpan> left, List<SelectedSpan> right) {
        boolean isNegated = operator.startsWith("!");
        if (right.isEmpty() || left.isEmpty() && !isNegated) {
            return List.of();
        }
        String relation = TraceqlParser.relationOf(operator);
        List<SelectedSpan> matches = related(relation, left, right, isNegated);
        if (!operator.startsWith("&") || matches.isEmpty()) {
            return matches;
        }
        // The spans that take part on the left are exactly the matches of the reverse relation.
        String reverse = switch (relation) {
            case ">" -> "<";
            case "<" -> ">";
            case ">>" -> "<<";
            case "<<" -> ">>";
            default -> relation;
        };
        return union(List.of(matches, related(reverse, matches, left, false)));
    }

    private List<SelectedSpan> related(String relation, List<SelectedSpan> left, List<SelectedSpan> right, boolean isNegated) {
        Predicate<TraceSpan> isRelated = switch (relation) {
            case ">" -> {
                BitSet parents = orders(left);
                yield span -> span.parent != null && parents.get(span.parent.order);
            }
            case ">>" -> hasAncestor(orders(left));
            case "<" -> {
                BitSet parents = new BitSet();
                left.stream().map(child -> child.span().parent).filter(parent -> parent != null).forEach(parent -> parents.set(parent.order));
                yield span -> parents.get(span.order);
            }
            case "<<" -> hasDescendant(left);
            default -> hasSibling(left);
        };
        List<SelectedSpan> matches = new ArrayList<>();
        for (SelectedSpan span : right) {
            interruption.check("relating spans");
            if (isRelated.test(span.span()) != isNegated) {
                matches.add(span);
            }
        }
        return matches;
    }

    private static BitSet orders(List<SelectedSpan> spans) {
        BitSet orders = new BitSet();
        spans.forEach(span -> orders.set(span.order()));
        return orders;
    }

    private static Predicate<TraceSpan> hasSibling(List<SelectedSpan> targets) {
        Map<String, Integer> byParent = new HashMap<>();
        BitSet orders = orders(targets);
        // A parent that was never received still relates its children.
        targets.stream().map(target -> target.span().parentId()).filter(id -> !id.isEmpty()).forEach(id -> byParent.merge(id, 1, Integer::sum));
        return span -> !span.parentId().isEmpty()
            && byParent.getOrDefault(span.parentId(), 0) > (orders.get(span.order) ? 1 : 0);
    }

    private Predicate<TraceSpan> hasDescendant(List<SelectedSpan> targets) {
        BitSet ancestors = new BitSet();
        for (SelectedSpan target : targets) {
            interruption.check("relating spans");
            for (TraceSpan span = target.span().parent; span != null && !ancestors.get(span.order); span = span.parent) {
                ancestors.set(span.order);
            }
        }
        return span -> ancestors.get(span.order);
    }

    /** Remembers the answer for each ancestor, so that a long chain of spans is not walked again for each of them. */
    private static Predicate<TraceSpan> hasAncestor(BitSet targets) {
        BitSet known = new BitSet();
        BitSet found = new BitSet();
        return start -> {
            TraceSpan end = start.parent;
            while (end != null && !targets.get(end.order) && !known.get(end.order)) {
                end = end.parent;
            }
            boolean isFound = end != null && (targets.get(end.order) || found.get(end.order));
            for (TraceSpan span = start.parent; span != end; span = span.parent) {
                known.set(span.order);
                found.set(span.order, isFound);
            }
            return isFound;
        };
    }
}
