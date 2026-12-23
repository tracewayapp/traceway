package com.tracewayapp.traceway.queries.promql.engine;

import com.tracewayapp.traceway.queries.promql.parser.Expr;
import java.util.List;
import java.util.function.LongUnaryOperator;

/** Which samples the selectors of a prepared query read. All values are in milliseconds unless noted. */
public final class SelectorTimes {
    /** An inclusive time range. */
    public record Span(long start, long end) {}

    private final long start;
    private final long end;
    private final long lookback;

    public SelectorTimes(long start, long end, long lookback) {
        this.start = start;
        this.end = end;
        this.lookback = lookback;
    }

    /** The oldest and the newest time the query reads, 0 and 0 when it selects nothing. */
    public Span all(Expr expr) {
        long[] bounds = {Long.MAX_VALUE, Long.MIN_VALUE};
        ExprPath.walk(expr, (node, path) -> {
            Span span = switch (node) {
                case Expr.Call call when call.function.name().equals("info") -> {
                    InfoReference reference = InfoReference.toSelectBy(call.args.getFirst());
                    Expr.VectorSelector selector = new Expr.VectorSelector();
                    selector.timestamp = reference.timestamp();
                    selector.originalOffset = reference.offset();
                    yield of(selector, path, 0);
                }
                case Expr.VectorSelector selector -> of(selector, path, rangeAround(path));
                default -> null;
            };
            if (span != null) {
                bounds[0] = Math.min(bounds[0], span.start());
                bounds[1] = Math.max(bounds[1], span.end());
            }
        });
        return bounds[1] == Long.MIN_VALUE ? new Span(0, 0) : new Span(bounds[0], bounds[1]);
    }

    /** The range in nanoseconds of the range selector right around a selector, 0 when it is an instant one. */
    static long rangeAround(List<Expr> path) {
        return !path.isEmpty() && path.getLast() instanceof Expr.MatrixSelector m ? m.range : 0;
    }

    /** What the selector reads under its ancestors; {@code range} is in nanoseconds. */
    Span of(Expr.VectorSelector selector, List<Expr> path, long range) {
        long from = start;
        long to = end;
        Enclosing subqueries = Enclosing.of(path);
        if (subqueries.timestamp() != null) {
            from = subqueries.timestamp();
            to = subqueries.timestamp();
        }
        if (selector.timestamp != null) {
            from = selector.timestamp;
            to = selector.timestamp;
        } else {
            long offset = subqueries.offset() / 1_000_000;
            from -= offset + subqueries.range() / 1_000_000;
            to -= offset;
        }
        if (range == 0) {
            from -= lookback - 1;
        } else if (selector.anchored || selector.smoothed) {
            from -= (lookback * 1_000_000 + range) / 1_000_000 - 1;
        } else {
            from -= range / 1_000_000 - 1;
        }
        if (selector.smoothed) {
            to += lookback;
        }
        long offset = selector.originalOffset / 1_000_000;
        return new Span(from - offset, to - offset);
    }

    /** The subqueries around a node taken together, in nanoseconds; the innermost {@code @} replaces what is outside. */
    record Enclosing(long offset, long range, Long timestamp) {
        static Enclosing of(List<Expr> path) {
            long offset = 0;
            long range = 0;
            Long timestamp = null;
            for (Expr node : path) {
                if (node instanceof Expr.Subquery s) {
                    offset += s.originalOffset;
                    range += s.range;
                    if (s.timestamp != null) {
                        offset = s.originalOffset;
                        range = s.range;
                        timestamp = s.timestamp;
                    }
                }
            }
            return new Enclosing(offset, range, timestamp);
        }
    }

    /** The step of the innermost subquery around a node, 0 when there is none. */
    static long subqueryStep(List<Expr> path, LongUnaryOperator defaultStep) {
        long step = 0;
        for (Expr node : path) {
            if (node instanceof Expr.Subquery s) {
                step = s.step == 0 ? defaultStep.applyAsLong(s.range / 1_000_000) : s.step / 1_000_000;
            }
        }
        return step;
    }

    /** Turns {@code @} modifiers into offsets from an evaluation time. */
    static void applyAtModifiers(long time, Expr expr) {
        ExprPath.walk(expr, (node, path) -> {
            switch (node) {
                case Expr.VectorSelector v -> v.offset = offset(time, v.timestamp, v.originalOffset, path);
                case Expr.Subquery s -> s.offset = offset(time, s.timestamp, s.originalOffset, path);
                default -> { }
            }
        });
    }

    private static long offset(long time, Long timestamp, long originalOffset, List<Expr> path) {
        if (timestamp == null) {
            return originalOffset;
        }
        Enclosing subqueries = Enclosing.of(path);
        long shift = subqueries.offset();
        if (subqueries.timestamp() != null) {
            shift += (time - subqueries.timestamp()) * 1_000_000;
        }
        return originalOffset + (time - timestamp) * 1_000_000 - shift;
    }
}
