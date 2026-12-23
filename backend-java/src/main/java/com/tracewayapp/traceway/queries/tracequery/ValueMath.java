package com.tracewayapp.traceway.queries.tracequery;

import com.tracewayapp.traceway.queries.text.GoMath;
import com.tracewayapp.traceway.queries.text.GoRegex;
import com.tracewayapp.traceway.queries.text.GoStrings;
import com.tracewayapp.traceway.queries.tracequery.TraceValue.Decimal;
import com.tracewayapp.traceway.queries.tracequery.TraceValue.Elapsed;
import com.tracewayapp.traceway.queries.tracequery.TraceValue.Flag;
import com.tracewayapp.traceway.queries.tracequery.TraceValue.Int;
import com.tracewayapp.traceway.queries.tracequery.TraceValue.Kind;
import com.tracewayapp.traceway.queries.tracequery.TraceValue.Many;
import com.tracewayapp.traceway.queries.tracequery.TraceValue.Numeric;
import com.tracewayapp.traceway.queries.tracequery.TraceValue.Status;
import com.tracewayapp.traceway.queries.tracequery.TraceValue.Text;
import java.util.Set;

/** The operators of TraceQL on two values. */
final class ValueMath {
    private static final Set<String> COMPARISONS = Set.of("=", "!=", "<", "<=", ">", ">=", "=~", "!~");
    /** What a comparison of values that have no order between them answers. */
    private static final int UNORDERED = 2;

    private ValueMath() {}

    static boolean isComparison(String operator) {
        return COMPARISONS.contains(operator);
    }

    /** The operator that says the same with its operands swapped. */
    static String mirror(String operator) {
        return switch (operator) {
            case "<" -> ">";
            case "<=" -> ">=";
            case ">" -> "<";
            case ">=" -> "<=";
            default -> operator;
        };
    }

    /**
     * A missing value matches nothing. An array matches when one of its elements does, for a negated operator when none does.
     * Values of unrelated types never match.
     *
     * @param regex of the right side of =~ and !~, else null
     */
    static boolean matches(String operator, TraceValue left, TraceValue right, GoRegex regex) {
        if (left.isMissing() || right.isMissing()) {
            return false;
        }
        if (left instanceof Many(var values)) {
            return switch (operator) {
                case "!=" -> values.stream().noneMatch(value -> matches("=", value, right, regex));
                case "!~" -> values.stream().noneMatch(value -> matches("=~", value, right, regex));
                default -> values.stream().anyMatch(value -> matches(operator, value, right, regex));
            };
        }
        if (operator.equals("=~") || operator.equals("!~")) {
            return left instanceof Text(String text) && regex != null && regex.matches(text) == operator.equals("=~");
        }
        return switch (left) {
            case Decimal(double value) when Double.isNaN(value) -> right instanceof Numeric && operator.equals("!=");
            case Numeric _ when right instanceof Decimal(double value) && Double.isNaN(value) -> operator.equals("!=");
            case Numeric l when right instanceof Numeric r -> holds(operator, compare(l, r));
            case Text(String l) when right instanceof Text(String r) -> holds(operator, GoStrings.compare(l, r));
            case Flag l when right instanceof Flag r -> holds(operator, l.equals(r) ? 0 : UNORDERED);
            case Status l when right instanceof Status r -> holds(operator, l.equals(r) ? 0 : UNORDERED);
            case Kind l when right instanceof Kind r -> holds(operator, l.equals(r) ? 0 : UNORDERED);
            default -> false;
        };
    }

    private static boolean holds(String operator, int order) {
        return switch (operator) {
            case "=" -> order == 0;
            case "!=" -> order != 0;
            default -> order != UNORDERED && switch (operator) {
                case "<" -> order < 0;
                case "<=" -> order <= 0;
                case ">" -> order > 0;
                case ">=" -> order >= 0;
                default -> false;
            };
        };
    }

    private static int compare(Numeric left, Numeric right) {
        if (left instanceof Decimal(double l)) {
            return right instanceof Decimal(double r) ? compare(l, r) : -compare(whole(right), l);
        }
        return right instanceof Decimal(double r) ? compare(whole(left), r) : Long.compare(whole(left), whole(right));
    }

    private static long whole(Numeric value) {
        return switch (value) {
            case Int(long number) -> number;
            case Elapsed(long nanos) -> nanos;
            case Decimal(double number) -> (long) number;
        };
    }

    /** Unlike {@link Double#compare}, both zeros are equal. */
    private static int compare(double left, double right) {
        return left < right ? -1 : left > right ? 1 : 0;
    }

    /** Exact, where converting the integer to a double would round it. */
    private static int compare(long left, double right) {
        if (right >= 0x1p63) {
            return -1;
        }
        if (right < -0x1p63) {
            return 1;
        }
        int order = Long.compare(left, (long) right);
        // Only the fraction can differ now.
        return order != 0 ? order : compare((double) left, right);
    }

    /** The mean after one more value, finite even where the sum or the difference would overflow. */
    static double updatedMean(double mean, double value, long count) {
        boolean sameSign = Double.doubleToRawLongBits(value) < 0 == Double.doubleToRawLongBits(mean) < 0;
        return sameSign ? mean + (value - mean) / count : mean - mean / count + value / count;
    }

    /**
     * Applies + - * / % or ^. Two integers stay an integer except in a division and a power. A duration stays one when it is
     * added to or subtracted from another, or scaled by a number.
     */
    static TraceValue compute(String operator, TraceValue left, TraceValue right) {
        if (!(left instanceof Numeric l) || !(right instanceof Numeric r)) {
            return TraceValue.MISSING;
        }
        if (l instanceof Int(long a) && r instanceof Int(long b)) {
            switch (operator) {
                case "+":
                    return new Int(a + b);
                case "-":
                    return new Int(a - b);
                case "*":
                    return new Int(a * b);
                case "%":
                    return b == 0 ? TraceValue.MISSING : new Int(a % b);
                default:
            }
        }
        double result = switch (operator) {
            case "+" -> l.asDouble() + r.asDouble();
            case "-" -> l.asDouble() - r.asDouble();
            case "*" -> l.asDouble() * r.asDouble();
            case "/" -> l.asDouble() / r.asDouble();
            case "%" -> GoMath.mod(l.asDouble(), r.asDouble());
            case "^" -> GoMath.pow(l.asDouble(), r.asDouble());
            default -> 0;
        };
        boolean ofTime = l instanceof Elapsed;
        boolean byTime = r instanceof Elapsed;
        boolean isDuration = switch (operator) {
            case "+", "-" -> ofTime || byTime;
            case "*" -> ofTime != byTime;
            case "/" -> ofTime && !byTime;
            default -> false;
        };
        return isDuration && Math.abs(result) < Long.MAX_VALUE ? new Elapsed((long) result) : new Decimal(result);
    }
}
