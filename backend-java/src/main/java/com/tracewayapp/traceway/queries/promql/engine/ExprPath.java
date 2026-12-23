package com.tracewayapp.traceway.queries.promql.engine;

import com.tracewayapp.traceway.queries.promql.parser.Expr;
import java.util.ArrayList;
import java.util.List;
import java.util.function.BiConsumer;

/** Visits a query with the ancestors of each node, outermost first. */
public final class ExprPath {
    private ExprPath() {}

    public static void walk(Expr expr, BiConsumer<Expr, List<Expr>> visitor) {
        walk(expr, new ArrayList<>(), visitor);
    }

    private static void walk(Expr expr, List<Expr> path, BiConsumer<Expr, List<Expr>> visitor) {
        visitor.accept(expr, path);
        path.add(expr);
        for (Expr child : expr.children()) {
            walk(child, path, visitor);
        }
        path.removeLast();
    }
}
