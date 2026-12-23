package com.tracewayapp.traceway.queries.promql.engine;

import com.tracewayapp.traceway.queries.promql.parser.Expr;
import com.tracewayapp.traceway.queries.promql.parser.TokenType;
import java.util.Set;

/**
 * Prepares a parsed query for its time range: folds {@code start()}, {@code step()} and the like into numbers, computes
 * durations, resolves {@code @ start()}, and marks what has the same value at every step so it is evaluated once.
 */
public final class Preprocessor {
    /** Functions whose value depends on the evaluation time even when all their arguments are fixed. */
    private static final Set<String> TIME_DEPENDENT = Set.of(
        "days_in_month", "day_of_month", "day_of_week", "day_of_year", "end", "hour", "minute", "month", "year",
        "predict_linear", "range", "start", "step", "time", "timestamp");

    private final long start;
    private final long end;
    private final long step;

    private Preprocessor(long start, long end, long step) {
        this.start = start;
        this.end = end;
        this.step = step;
    }

    /** Rewrites the query in place and returns its new root. Times and step are in milliseconds. */
    public static Expr prepare(Expr expr, long start, long end, long step) {
        ExprPath.walk(expr, (node, path) -> {
            if (node instanceof Expr.VectorSelector selector) {
                selector.skipHistogramBuckets = onlyNeedsHistogramStats(path, selector.skipHistogramBuckets);
            }
        });
        Preprocessor preprocessor = new Preprocessor(start, end, step);
        Expr folded = preprocessor.fold(expr);
        new DurationMath(step * 1_000_000, (end - start) * 1_000_000).resolve(folded);
        return preprocessor.mark(folded).wrapped(folded);
    }

    private static boolean onlyNeedsHistogramStats(java.util.List<Expr> path, boolean initially) {
        boolean skip = initially;
        for (Expr ancestor : path.reversed()) {
            switch (ancestor) {
                case Expr.Subquery s -> {
                    return false;
                }
                case Expr.Call call -> {
                    switch (call.function.name()) {
                        case "histogram_count", "histogram_sum", "histogram_avg", "timestamp", "start_timestamp", "absent" ->
                            skip = true;
                        case "histogram_quantile", "histogram_quantiles", "histogram_fraction", "histogram_stddev",
                             "histogram_stdvar", "changes" -> {
                            return false;
                        }
                        default -> { }
                    }
                }
                case Expr.Aggregate a when a.op == TokenType.COUNT_VALUES -> {
                    return false;
                }
                case Expr.Binary b when b.op == TokenType.TRIM_UPPER || b.op == TokenType.TRIM_LOWER
                    || b.op == TokenType.EQLC || b.op == TokenType.NEQ -> {
                    return false;
                }
                default -> { }
            }
        }
        return skip;
    }

    private Expr fold(Expr expr) {
        switch (expr) {
            case Expr.Call call -> {
                Double constant = switch (call.function.name()) {
                    case "start" -> start / 1000.0;
                    case "end" -> end / 1000.0;
                    case "range" -> DurationMath.seconds((end - start) * 1_000_000);
                    case "step" -> start == end ? 0 : DurationMath.seconds(step * 1_000_000);
                    default -> null;
                };
                if (constant != null) {
                    return new Expr.NumberLiteral(constant, call.range());
                }
                call.args.replaceAll(this::fold);
            }
            case Expr.Binary e -> {
                e.left = fold(e.left);
                e.right = fold(e.right);
            }
            case Expr.Aggregate e -> {
                e.expr = fold(e.expr);
                e.param = e.param == null ? null : fold(e.param);
            }
            case Expr.Unary e -> e.expr = fold(e.expr);
            case Expr.Paren e -> e.expr = fold(e.expr);
            case Expr.Subquery e -> e.expr = fold(e.expr);
            default -> { }
        }
        return expr;
    }

    /**
     * What evaluation may assume about an expression.
     *
     * @param invariant it has the same value at every step
     * @param wrap it is worth evaluating once and repeating
     */
    private record Marks(boolean invariant, boolean wrap) {
        static final Marks NONE = new Marks(false, false);
        static final Marks BOTH = new Marks(true, true);

        Expr wrapped(Expr expr) {
            return wrap ? new Expr.StepInvariant(expr) : expr;
        }
    }

    private Marks mark(Expr expr) {
        return switch (expr) {
            case Expr.VectorSelector e -> {
                if (e.startOrEnd != null) {
                    e.timestamp = resolve(e.startOrEnd);
                }
                yield e.timestamp != null ? Marks.BOTH : Marks.NONE;
            }
            case Expr.MatrixSelector e -> new Marks(mark(e.selector).invariant(), false);
            case Expr.Subquery e -> {
                if (mark(e.expr).invariant()) {
                    e.expr = new Expr.StepInvariant(e.expr);
                }
                if (e.startOrEnd != null) {
                    e.timestamp = resolve(e.startOrEnd);
                }
                yield new Marks(e.timestamp != null, false);
            }
            case Expr.Aggregate e -> {
                e.expr = withoutParens(e.expr);
                e.param = e.param == null ? null : withoutParens(e.param);
                yield mark(e.expr);
            }
            case Expr.Binary e -> {
                Marks left = mark(e.left);
                Marks right = mark(e.right);
                if (left.invariant() && right.invariant()) {
                    yield Marks.BOTH;
                }
                e.left = left.wrapped(e.left);
                e.right = right.wrapped(e.right);
                yield Marks.NONE;
            }
            case Expr.Call e -> mark(e);
            case Expr.Paren e -> mark(e.expr);
            case Expr.Unary e -> mark(e.expr);
            case Expr.StringLiteral e -> new Marks(true, false);
            case Expr.NumberLiteral e -> new Marks(true, false);
            default -> throw new IllegalStateException("found unexpected node " + expr);
        };
    }

    private Marks mark(Expr.Call call) {
        String name = call.function.name();
        boolean info = name.equals("info");
        boolean invariant = !TIME_DEPENDENT.contains(name);
        // timestamp() of a selector at a fixed time is fixed; of any other expression it is the evaluation time.
        boolean fixedTimestamp = name.equals("timestamp");
        Marks[] args = new Marks[call.args.size()];
        for (int i = 0; i < args.length; i++) {
            Expr arg = withoutParens(call.args.get(i));
            call.args.set(i, arg);
            args[i] = mark(arg);
            if (info && i == 1) {
                // The second argument of info holds matchers and is never evaluated.
                args[i] = new Marks(args[i].invariant(), false);
                continue;
            }
            invariant &= args[i].invariant();
            fixedTimestamp &= args[i].invariant() && arg instanceof Expr.VectorSelector;
        }
        if (info) {
            invariant &= InfoReference.of(call.args.getFirst()).uniform();
        }
        if (invariant || fixedTimestamp) {
            return Marks.BOTH;
        }
        for (int i = 0; i < args.length; i++) {
            call.args.set(i, args[i].wrapped(call.args.get(i)));
        }
        return Marks.NONE;
    }

    private long resolve(TokenType startOrEnd) {
        return startOrEnd == TokenType.START ? start : end;
    }

    private static Expr withoutParens(Expr expr) {
        Expr inner = expr;
        while (inner instanceof Expr.Paren p) {
            inner = p.expr;
        }
        return inner;
    }
}
