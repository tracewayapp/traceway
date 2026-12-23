package com.tracewayapp.traceway.queries.promql.engine;

import com.tracewayapp.traceway.queries.promql.parser.Expr;
import com.tracewayapp.traceway.queries.promql.parser.ValueType;
import java.util.ArrayList;
import java.util.List;

/**
 * The time at which {@code info()} looks up info series: that of the selectors in its first argument.
 *
 * @param timestamp the {@code @} time in milliseconds, or null
 * @param offset nanoseconds
 * @param uniform whether every selector of the argument agrees on it
 */
record InfoReference(Long timestamp, long offset, boolean uniform) {
    static InfoReference of(Expr expr) {
        Search search = new Search();
        search.inspect(expr, new ArrayList<>());
        if (search.first == null) {
            return new InfoReference(null, 0, false);
        }
        return new InfoReference(search.first.timestamp(), search.first.offset(), search.uniform && !search.referenceFree);
    }

    /** The reference to select by, which is the evaluation time when the selectors disagree. */
    static InfoReference toSelectBy(Expr expr) {
        InfoReference reference = of(expr);
        return reference.uniform ? reference : new InfoReference(null, 0, false);
    }

    private boolean sameTime(InfoReference other) {
        if (timestamp == null || other.timestamp == null) {
            return timestamp == null && other.timestamp == null && offset / 1_000_000 == other.offset / 1_000_000;
        }
        return timestamp - offset / 1_000_000 == other.timestamp - other.offset / 1_000_000;
    }

    private static final class Search {
        InfoReference first;
        boolean uniform = true;
        /** Set when a part of the expression has no selector, so its samples are at the evaluation time. */
        boolean referenceFree;

        boolean inspect(Expr expr, List<Expr> path) {
            if (expr.type() != ValueType.VECTOR && expr.type() != ValueType.MATRIX) {
                return false;
            }
            if (expr instanceof Expr.VectorSelector selector) {
                InfoReference reference = referenceOf(selector, path);
                if (first == null) {
                    first = reference;
                } else if (!first.sameTime(reference)) {
                    uniform = false;
                }
                return true;
            }
            path.add(expr);
            try {
                if (expr instanceof Expr.Call call && call.function.name().equals("info")) {
                    return inspect(call.args.getFirst(), path);
                }
                boolean found = false;
                for (Expr child : expr.children()) {
                    found |= inspect(child, path);
                }
                referenceFree |= !found;
                return found;
            } finally {
                path.removeLast();
            }
        }

        private static InfoReference referenceOf(Expr.VectorSelector selector, List<Expr> path) {
            Long timestamp = selector.timestamp;
            long offset = selector.originalOffset;
            for (int i = path.size() - 1; timestamp == null && i >= 0; i--) {
                if (path.get(i) instanceof Expr.Subquery subquery) {
                    offset += subquery.originalOffset;
                    timestamp = subquery.timestamp;
                }
            }
            return new InfoReference(timestamp, offset, true);
        }
    }
}
