package com.tracewayapp.traceway.util;

import java.math.BigDecimal;
import java.math.MathContext;
import java.util.regex.Pattern;

/** Go's {@code strconv.ParseFloat} and {@code strconv.FormatFloat}. */
public final class GoFloat {
    private static final Pattern NUMBER =
            Pattern.compile("[+-]?(\\d++(\\.\\d*+)?|\\.\\d++)([eE][+-]?\\d++)?|[+-]?0[xX]\\p{XDigit}*+\\.?\\p{XDigit}*+[pP][+-]?\\d++");
    private static final Pattern INFINITE = Pattern.compile("[+-]?inf(inity)?", Pattern.CASE_INSENSITIVE);
    private static final MathContext ONE_DIGIT = new MathContext(1);

    /** Go literal syntax: an underscore stands between two digits, or between a hex prefix and a digit. */
    private static final Pattern MISPLACED_UNDERSCORE = Pattern.compile("(?<![0-9])_|_(?![0-9])");
    private static final Pattern MISPLACED_HEX_UNDERSCORE = Pattern.compile("(?<![0-9a-fA-FxX])_|_(?!\\p{XDigit})");
    private static final Pattern HEX = Pattern.compile("[+-]?0[xX].*");

    private GoFloat() {}

    /** {@code ParseFloat(s, 64)}, or null when it is an error: no spaces, no type suffix, no overflow. */
    public static Double parse(String s) {
        if (INFINITE.matcher(s).matches()) {
            return s.startsWith("-") ? Double.NEGATIVE_INFINITY : Double.POSITIVE_INFINITY;
        }
        if (s.equalsIgnoreCase("nan")) {
            return Double.NaN;
        }
        if (s.indexOf('_') >= 0) {
            if ((HEX.matcher(s).matches() ? MISPLACED_HEX_UNDERSCORE : MISPLACED_UNDERSCORE).matcher(s).find()) {
                return null;
            }
            s = s.replace("_", "");
        }
        if (!NUMBER.matcher(s).matches()) {
            return null;
        }
        try {
            double value = Double.parseDouble(s);
            return Double.isInfinite(value) ? null : value;
        } catch (NumberFormatException e) {
            return null;
        }
    }

    /** The fewest digits that read back as {@code f}. Java writes at least two, so 5e-324 comes out as 4.9E-324. */
    public static BigDecimal shortest(double f) {
        BigDecimal digits = new BigDecimal(Double.toString(f)).stripTrailingZeros();
        BigDecimal one = digits.round(ONE_DIGIT);
        return digits.precision() == 2 && one.doubleValue() == f ? one : digits;
    }

    public static BigDecimal shortest(float f) {
        BigDecimal digits = new BigDecimal(Float.toString(f)).stripTrailingZeros();
        BigDecimal one = digits.round(ONE_DIGIT);
        return digits.precision() == 2 && one.floatValue() == f ? one : digits;
    }

    /** {@code FormatFloat(f, 'g', -1, 64)}: the shortest text that reads back, with an exponent below 1e-4 or from 1e6. */
    public static String formatG(double f) {
        if (Double.isNaN(f)) {
            return "NaN";
        }
        if (Double.isInfinite(f)) {
            return f > 0 ? "+Inf" : "-Inf";
        }
        if (f == 0) {
            return 1 / f < 0 ? "-0" : "0";
        }
        BigDecimal shortest = shortest(f);
        int exponent = shortest.precision() - shortest.scale() - 1;
        if (exponent >= -4 && exponent < 6) {
            return shortest.toPlainString();
        }
        String digits = shortest.unscaledValue().abs().toString();
        StringBuilder out = new StringBuilder(f < 0 ? "-" : "").append(digits.charAt(0));
        if (digits.length() > 1) {
            out.append('.').append(digits, 1, digits.length());
        }
        out.append('e').append(exponent < 0 ? '-' : '+');
        int magnitude = Math.abs(exponent);
        return (magnitude < 10 ? out.append('0') : out).append(magnitude).toString();
    }

    /** {@code FormatFloat(f, 'f', -1, 64)}: the shortest text that reads back, never with an exponent. */
    public static String formatF(double f) {
        if (Double.isNaN(f) || Double.isInfinite(f) || f == 0) {
            return formatG(f);
        }
        return shortest(f).toPlainString();
    }
}
