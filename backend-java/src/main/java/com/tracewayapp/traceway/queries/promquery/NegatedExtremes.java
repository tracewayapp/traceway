package com.tracewayapp.traceway.queries.promquery;

import com.tracewayapp.traceway.queries.promql.parser.Expr;
import com.tracewayapp.traceway.queries.promql.parser.Function;
import com.tracewayapp.traceway.queries.promql.parser.TokenType;

/**
 * Rewrites {@code max_over_time((-e)[r:s])} as {@code -min_over_time(e[r:s])}, and the other way around, which is the same
 * result. The engine names the function a selector is read for by walking up past a unary minus, so without the rewrite the
 * bucket maxima of e would be read where the query needs its minima.
 */
final class NegatedExtremes {
    private NegatedExtremes() {}

    /** Changes the query in place and returns its new root. */
    static Expr rewrite(Expr expr) {
        switch (expr) {
            case Expr.Aggregate n -> {
                n.expr = rewrite(n.expr);
                if (n.param != null) {
                    n.param = rewrite(n.param);
                }
            }
            case Expr.Binary n -> {
                n.left = rewrite(n.left);
                n.right = rewrite(n.right);
            }
            case Expr.Paren n -> n.expr = rewrite(n.expr);
            case Expr.Unary n -> n.expr = rewrite(n.expr);
            case Expr.Subquery n -> n.expr = rewrite(n.expr);
            case Expr.Call n -> {
                return rewriteCall(n);
            }
            default -> { }
        }
        return expr;
    }

    private static Expr rewriteCall(Expr.Call call) {
        call.args = call.args.stream().map(NegatedExtremes::rewrite).toList();
        String opposite = switch (call.function.name()) {
            case "max_over_time" -> "min_over_time";
            case "min_over_time" -> "max_over_time";
            default -> null;
        };
        if (opposite == null || !(call.args.getFirst() instanceof Expr.Subquery subquery)) {
            return call;
        }
        Expr inner = subquery.expr;
        while (inner instanceof Expr.Paren paren) {
            inner = paren.expr;
        }
        if (!(inner instanceof Expr.Unary negation) || negation.op != TokenType.SUB) {
            return call;
        }
        subquery.expr = negation.expr;
        call.function = Function.find(opposite);
        // The flipped call may hold another negation, as in max_over_time((- -x)[1h:]).
        return new Expr.Unary(TokenType.SUB, rewriteCall(call), negation.range().start());
    }
}
