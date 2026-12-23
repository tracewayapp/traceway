package com.tracewayapp.traceway.queries.promql.parser;

import com.tracewayapp.traceway.queries.promql.parser.Expr.DurationExpr;
import com.tracewayapp.traceway.queries.promql.parser.Expr.MatrixSelector;
import com.tracewayapp.traceway.queries.promql.parser.Expr.NumberLiteral;
import com.tracewayapp.traceway.queries.promql.parser.Expr.Subquery;
import com.tracewayapp.traceway.queries.promql.parser.Expr.VectorSelector;
import com.tracewayapp.traceway.queries.text.GoFloat;

/** Applies {@code offset}, {@code @}, {@code anchored} and {@code smoothed} to the selector or subquery before them. */
final class Modifiers {
    private static final String NOT_A_SELECTOR =
        " modifier must be preceded by an instant vector selector or range vector selector or a subquery";

    private Modifiers() {}

    static void offset(PromqlParser parser, Expr target, Expr offset) {
        long nanos = PromqlParser.nanos(offset);
        DurationExpr expr = offset instanceof NumberLiteral ? null : (DurationExpr) offset;
        VectorSelector vector = target instanceof MatrixSelector m ? m.vector()
            : target instanceof VectorSelector v ? v : null;
        if (vector == null && !(target instanceof Subquery)) {
            parser.error(target.range(), target instanceof MatrixSelector
                ? "ranges only allowed for vector selectors" : "offset" + NOT_A_SELECTOR);
            return;
        }
        boolean set = vector != null ? vector.originalOffset != 0 || vector.originalOffsetExpr != null
            : ((Subquery) target).originalOffset != 0 || ((Subquery) target).originalOffsetExpr != null;
        if (set) {
            parser.error(target.range(), "offset may not be set multiple times");
        } else if (vector != null) {
            vector.originalOffset = nanos;
            vector.originalOffsetExpr = expr;
        } else {
            ((Subquery) target).originalOffset = nanos;
            ((Subquery) target).originalOffsetExpr = expr;
        }
        endAt(target, parser.lastClosing());
    }

    private static void endAt(Expr target, int end) {
        switch (target) {
            case VectorSelector v -> v.endAt(end);
            case MatrixSelector m -> m.end = end;
            case Subquery s -> s.end = end;
            default -> { }
        }
    }

    static void anchored(PromqlParser parser, Expr target) {
        extended(parser, target, "anchored");
    }

    static void smoothed(PromqlParser parser, Expr target) {
        extended(parser, target, "smoothed");
    }

    private static void extended(PromqlParser parser, Expr target, String modifier) {
        VectorSelector vector;
        switch (target) {
            case VectorSelector v -> vector = v;
            case MatrixSelector m -> vector = m.vector();
            case Subquery s -> {
                parser.error(s.range(), modifier + " modifier is not supported for subqueries");
                return;
            }
            default -> {
                parser.error(target.range(), modifier + " modifier not implemented");
                return;
            }
        }
        if (vector == null) {
            return;
        }
        if (modifier.equals("anchored")) {
            vector.anchored = true;
        } else {
            vector.smoothed = true;
        }
        if (vector.anchored && vector.smoothed) {
            parser.error(target.range(), "anchored and smoothed modifiers cannot be used together");
        }
    }

    static void timestamp(PromqlParser parser, Expr target, double seconds) {
        if (Double.isNaN(seconds) || seconds >= 0x1p63 || seconds <= -0x1p63) {
            parser.error(target.range(), "timestamp out of bounds for @ modifier: " + GoFloat.f(seconds, 6));
        }
        at(parser, target, roundHalfAway(seconds * 1000), null);
    }

    static void startOrEnd(PromqlParser parser, Expr target, TokenType which) {
        at(parser, target, null, which);
    }

    private static Long roundHalfAway(double value) {
        return (long) Math.copySign(Math.floor(Math.abs(value) + 0.5), value);
    }

    private static void at(PromqlParser parser, Expr target, Long timestamp, TokenType which) {
        VectorSelector vector = target instanceof MatrixSelector m ? m.vector()
            : target instanceof VectorSelector v ? v : null;
        Subquery subquery = target instanceof Subquery s ? s : null;
        if (vector == null && subquery == null) {
            parser.error(target.range(), target instanceof MatrixSelector
                ? "ranges only allowed for vector selectors" : "@" + NOT_A_SELECTOR);
            return;
        }
        boolean set = vector != null ? vector.timestamp != null || vector.startOrEnd != null
            : subquery.timestamp != null || subquery.startOrEnd != null;
        if (set) {
            parser.error(target.range(), "@ <timestamp> may not be set multiple times");
            return;
        }
        if (vector != null) {
            vector.timestamp = timestamp;
            vector.startOrEnd = which;
        } else {
            subquery.timestamp = timestamp;
            subquery.startOrEnd = which;
        }
        endAt(target, parser.lastClosing());
    }
}
