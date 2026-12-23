package com.tracewayapp.traceway.queries.promql.parser;

import com.tracewayapp.traceway.queries.promql.labels.Matcher;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;

/**
 * A node of a parsed query. Nodes are mutable where the engine and the read planner rewrite a query before it runs;
 * {@link #toString()} is the canonical PromQL and {@link #pretty()} the form broken over lines.
 */
public abstract sealed class Expr {
    public abstract ValueType type();

    public abstract PositionRange range();

    /** The operands in evaluation order. */
    public List<Expr> children() {
        return List.of();
    }

    /** Visits the node and everything below it, parents first. */
    public void walk(Consumer<Expr> visitor) {
        visitor.accept(this);
        for (Expr child : children()) {
            child.walk(visitor);
        }
    }

    @Override
    public String toString() {
        StringBuilder out = new StringBuilder();
        new Printer(out).print(this);
        return out.toString();
    }

    public String pretty() {
        return PrettyPrinter.format(this);
    }

    /** {@code sum by (job) (...)}. */
    public static final class Aggregate extends Expr {
        public TokenType op;
        public Expr expr;
        /** The k, quantile or label name some aggregations take, else null. */
        public Expr param;
        public List<String> grouping = List.of();
        public boolean without;
        PositionRange range = PositionRange.ZERO;

        @Override
        public ValueType type() {
            return ValueType.VECTOR;
        }

        @Override
        public PositionRange range() {
            return range;
        }

        @Override
        public List<Expr> children() {
            List<Expr> children = new ArrayList<>(2);
            if (expr != null) {
                children.add(expr);
            }
            if (param != null) {
                children.add(param);
            }
            return children;
        }
    }

    /** An operation on two sides; {@code matching} is null when one side is a scalar. */
    public static final class Binary extends Expr {
        public TokenType op;
        public Expr left;
        public Expr right;
        public VectorMatching matching = new VectorMatching();
        public boolean returnBool;
        PositionRange range = PositionRange.ZERO;

        @Override
        public ValueType type() {
            return left.type() == ValueType.SCALAR && right.type() == ValueType.SCALAR ? ValueType.SCALAR : ValueType.VECTOR;
        }

        @Override
        public PositionRange range() {
            return range;
        }

        @Override
        public List<Expr> children() {
            return List.of(left, right);
        }
    }

    /** Arithmetic on durations, such as {@code [5m * 2]} or {@code offset step()}. */
    public static final class DurationExpr extends Expr {
        public final TokenType op;
        /** Null for a unary operation; both sides are null for {@code step()} and {@code range()}. */
        public final Expr left;
        public final Expr right;
        boolean wrapped;
        private final PositionRange range;

        DurationExpr(TokenType op, Expr left, Expr right, int start, int end) {
            this.op = op;
            this.left = left;
            this.right = right;
            if (op == TokenType.MIN_OF || op == TokenType.MAX_OF || left == null && right == null) {
                range = new PositionRange(start, end);
            } else if (left == null) {
                range = new PositionRange(start, right.range().end());
            } else {
                range = PositionRange.of(left.range(), right.range());
            }
        }

        @Override
        public ValueType type() {
            return ValueType.SCALAR;
        }

        @Override
        public PositionRange range() {
            return range;
        }
    }

    public static final class Call extends Expr {
        public Function function;
        public List<Expr> args;
        private final PositionRange range;

        public Call(Function function, List<Expr> args, PositionRange range) {
            this.function = function;
            this.args = args;
            this.range = range;
        }

        @Override
        public ValueType type() {
            return function.returnType();
        }

        @Override
        public PositionRange range() {
            return range;
        }

        @Override
        public List<Expr> children() {
            return args;
        }
    }

    /** A selector with a range, {@code http_requests_total[5m]}. */
    public static final class MatrixSelector extends Expr {
        public Expr selector;
        /** Nanoseconds. */
        public long range;
        public DurationExpr rangeExpr;
        int end;

        /** The selector inside the brackets, null when the query is invalid. */
        public VectorSelector vector() {
            return selector instanceof VectorSelector v ? v : null;
        }

        @Override
        public ValueType type() {
            return ValueType.MATRIX;
        }

        @Override
        public PositionRange range() {
            return new PositionRange(selector.range().start(), end);
        }

        @Override
        public List<Expr> children() {
            return List.of(selector);
        }
    }

    /** An instant expression evaluated over a range, {@code rate(x[5m])[1h:1m]}. */
    public static final class Subquery extends Expr {
        public Expr expr;
        /** Nanoseconds, like the offsets and the step. */
        public long range;
        public DurationExpr rangeExpr;
        public long originalOffset;
        public DurationExpr originalOffsetExpr;
        /** The offset the engine applies, with the {@code @} modifier worked in. */
        public long offset;
        /** The {@code @} time in milliseconds, or null. */
        public Long timestamp;
        /** START or END when {@code @ start()} or {@code @ end()} was written. */
        public TokenType startOrEnd;
        public long step;
        public DurationExpr stepExpr;
        int end;

        @Override
        public ValueType type() {
            return ValueType.MATRIX;
        }

        @Override
        public PositionRange range() {
            return new PositionRange(expr.range().start(), end);
        }

        @Override
        public List<Expr> children() {
            return List.of(expr);
        }
    }

    public static final class NumberLiteral extends Expr {
        public double value;
        /** Written as a duration, and printed as one. */
        boolean duration;
        PositionRange range = PositionRange.ZERO;

        NumberLiteral(double value, boolean duration, PositionRange range) {
            this.value = value;
            this.duration = duration;
            this.range = range;
        }

        public NumberLiteral(double value, PositionRange range) {
            this(value, false, range);
        }

        public NumberLiteral(double value) {
            this(value, false, PositionRange.ZERO);
        }

        @Override
        public ValueType type() {
            return ValueType.SCALAR;
        }

        @Override
        public PositionRange range() {
            return range;
        }
    }

    public static final class StringLiteral extends Expr {
        public final String value;
        private final PositionRange range;

        public StringLiteral(String value, PositionRange range) {
            this.value = value;
            this.range = range;
        }

        @Override
        public ValueType type() {
            return ValueType.STRING;
        }

        @Override
        public PositionRange range() {
            return range;
        }
    }

    public static final class Paren extends Expr {
        public Expr expr;
        private final PositionRange range;

        public Paren(Expr expr, PositionRange range) {
            this.expr = expr;
            this.range = range;
        }

        @Override
        public ValueType type() {
            return expr.type();
        }

        @Override
        public PositionRange range() {
            return range;
        }

        @Override
        public List<Expr> children() {
            return List.of(expr);
        }
    }

    public static final class Unary extends Expr {
        public final TokenType op;
        public Expr expr;
        private final PositionRange range;

        public Unary(TokenType op, Expr expr, int start) {
            this.op = op;
            this.expr = expr;
            this.range = new PositionRange(start, expr.range().end());
        }

        @Override
        public ValueType type() {
            return expr.type();
        }

        @Override
        public PositionRange range() {
            return range;
        }

        @Override
        public List<Expr> children() {
            return List.of(expr);
        }
    }

    /** Marks an expression that has one value over the whole range; the engine adds it, the parser never does. */
    public static final class StepInvariant extends Expr {
        public final Expr expr;

        public StepInvariant(Expr expr) {
            this.expr = expr;
        }

        @Override
        public ValueType type() {
            return expr.type();
        }

        @Override
        public PositionRange range() {
            return expr.range();
        }

        @Override
        public List<Expr> children() {
            return List.of(expr);
        }
    }

    public static final class VectorSelector extends Expr {
        /** The metric name written in front of the braces, else empty. It is among the matchers too. */
        public String name = "";
        public List<Matcher> matchers = new ArrayList<>();
        /** Nanoseconds. */
        public long originalOffset;
        public DurationExpr originalOffsetExpr;
        /** The offset the engine applies, with the {@code @} modifier worked in. */
        public long offset;
        /** The {@code @} time in milliseconds, or null. */
        public Long timestamp;
        /** START or END when {@code @ start()} or {@code @ end()} was written. */
        public TokenType startOrEnd;
        public boolean anchored;
        public boolean smoothed;
        /** Set when the query only needs count and sum of the histograms it reads. */
        public boolean skipHistogramBuckets;
        boolean mayMatchEverything;
        PositionRange range = PositionRange.ZERO;

        void endAt(int end) {
            range = new PositionRange(range.start(), end);
        }

        @Override
        public ValueType type() {
            return ValueType.VECTOR;
        }

        @Override
        public PositionRange range() {
            return range;
        }
    }
}
