package com.tracewayapp.traceway.query.promql.engine;

import com.tracewayapp.traceway.query.promql.parser.Expr;
import com.tracewayapp.traceway.util.PortableMath;

/** Works out the durations a query computes, such as {@code [step() * 2]}. */
final class DurationMath {
    private static final double MAX_SECONDS = 0x1p63 / 1e9;

    private final double step;
    private final double range;

    /** Both in nanoseconds. */
    DurationMath(long step, long range) {
        this.step = seconds(step);
        this.range = seconds(range);
    }

    static double seconds(long nanos) {
        return nanos / 1_000_000_000 + nanos % 1_000_000_000 / 1e9;
    }

    void resolve(Expr expr) {
        expr.walk(node -> {
            switch (node) {
                case Expr.VectorSelector v when v.originalOffsetExpr != null ->
                    v.originalOffset = nanos(v.originalOffsetExpr, true);
                case Expr.MatrixSelector m when m.rangeExpr != null -> m.range = nanos(m.rangeExpr, false);
                case Expr.Subquery s -> {
                    if (s.originalOffsetExpr != null) {
                        s.originalOffset = nanos(s.originalOffsetExpr, true);
                    }
                    if (s.stepExpr != null) {
                        s.step = nanos(s.stepExpr, false);
                    }
                    if (s.rangeExpr != null) {
                        s.range = nanos(s.rangeExpr, false);
                    }
                }
                default -> { }
            }
        });
    }

    private long nanos(Expr expr, boolean negativeAllowed) {
        double seconds = evaluate(expr);
        if (Double.isNaN(seconds) || Double.isInfinite(seconds)) {
            throw error(expr, "duration is NaN or infinite");
        }
        if (seconds <= 0 && !negativeAllowed) {
            throw error(expr, "duration must be greater than 0");
        }
        if (Math.abs(seconds) > MAX_SECONDS) {
            throw error(expr, "duration is out of range");
        }
        return (long) (seconds * 1000) * 1_000_000;
    }

    private static QueryException error(Expr expr, String message) {
        return QueryException.execution(expr.range().start() + ":" + expr.range().end() + ": " + message);
    }

    private double evaluate(Expr expr) {
        if (expr instanceof Expr.NumberLiteral n) {
            return n.value;
        }
        Expr.DurationExpr e = (Expr.DurationExpr) expr;
        double left = e.left == null ? 0 : evaluate(e.left);
        double right = e.right == null ? 0 : evaluate(e.right);
        return switch (e.op) {
            case STEP -> step;
            case RANGE -> range;
            case MIN_OF -> Math.min(left, right);
            case MAX_OF -> Math.max(left, right);
            case ADD -> left + right;
            case SUB -> e.left == null ? -right : left - right;
            case MUL -> left * right;
            case DIV -> {
                if (right == 0) {
                    throw error(expr, "division by zero");
                }
                yield left / right;
            }
            case MOD -> {
                if (right == 0) {
                    throw error(expr, "modulo by zero");
                }
                yield PortableMath.mod(left, right);
            }
            case POW -> PortableMath.pow(left, right);
            default -> throw new IllegalStateException("unexpected duration operator " + e.op);
        };
    }
}
