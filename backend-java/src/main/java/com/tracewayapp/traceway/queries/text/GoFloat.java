package com.tracewayapp.traceway.queries.text;

import java.math.BigDecimal;
import java.math.MathContext;
import java.math.RoundingMode;

/** Go's float text: {@code strconv.FormatFloat}, {@code strconv.ParseFloat} and fmt's {@code %g} and {@code %f}. */
public final class GoFloat {
    private GoFloat() {}

    /** The digits of a finite positive number: {@code 0.digits × 10^point}. */
    private record Decimal(String digits, int point) {
        static Decimal shortest(double abs) {
            String text = Double.toString(abs);
            int e = text.indexOf('E');
            int exponent = e < 0 ? 0 : Integer.parseInt(text.substring(e + 1));
            String mantissa = e < 0 ? text : text.substring(0, e);
            int dot = mantissa.indexOf('.');
            Decimal decimal = of(mantissa.substring(0, dot) + mantissa.substring(dot + 1), dot + exponent);
            // Double.toString always considers two digits, so 5e-324 comes out as 4.9E-324.
            if (decimal.digits.length() == 2) {
                BigDecimal one = new BigDecimal(text).round(new MathContext(1, RoundingMode.HALF_EVEN));
                if (one.doubleValue() == abs) {
                    return of(one);
                }
            }
            return decimal;
        }

        static Decimal of(BigDecimal value) {
            String digits = value.unscaledValue().toString();
            return of(digits, digits.length() - value.scale());
        }

        static Decimal of(String digits, int point) {
            int start = 0;
            while (start < digits.length() - 1 && digits.charAt(start) == '0') {
                start++;
            }
            int end = digits.length();
            while (end > start + 1 && digits.charAt(end - 1) == '0') {
                end--;
            }
            return new Decimal(digits.substring(start, end), point - start);
        }

        String exponential() {
            int exp = point - 1;
            StringBuilder out = new StringBuilder(digits.length() + 6).append(digits.charAt(0));
            if (digits.length() > 1) {
                out.append('.').append(digits, 1, digits.length());
            }
            out.append('e').append(exp < 0 ? '-' : '+');
            int magnitude = Math.abs(exp);
            if (magnitude < 10) {
                out.append('0');
            }
            return out.append(magnitude).toString();
        }

        String plain() {
            if (point <= 0) {
                return "0." + "0".repeat(-point) + digits;
            }
            if (digits.length() <= point) {
                return digits + "0".repeat(point - digits.length());
            }
            return digits.substring(0, point) + "." + digits.substring(point);
        }
    }

    private static String special(double f) {
        if (Double.isNaN(f)) {
            return "NaN";
        }
        return f > 0 ? "+Inf" : "-Inf";
    }

    private static String signed(double f, String abs) {
        return Double.doubleToRawLongBits(f) < 0 ? "-" + abs : abs;
    }

    /** {@code strconv.FormatFloat(f, 'g', -1, 64)}, which is also fmt's {@code %g} and {@code %v}. */
    public static String g(double f) {
        if (Double.isNaN(f) || Double.isInfinite(f)) {
            return special(f);
        }
        if (f == 0) {
            return signed(f, "0");
        }
        Decimal d = Decimal.shortest(Math.abs(f));
        int exp = d.point - 1;
        return signed(f, exp < -4 || exp >= 6 ? d.exponential() : d.plain());
    }

    /** fmt's {@code %.<precision>g}. */
    public static String g(double f, int precision) {
        if (Double.isNaN(f) || Double.isInfinite(f)) {
            return special(f);
        }
        if (f == 0) {
            return signed(f, "0");
        }
        Decimal d = Decimal.of(new BigDecimal(Math.abs(f)).round(new MathContext(precision, RoundingMode.HALF_EVEN)));
        int exp = d.point - 1;
        int limit = precision > d.digits.length() && d.digits.length() >= d.point ? d.digits.length() : precision;
        return signed(f, exp < -4 || exp >= limit ? d.exponential() : d.plain());
    }

    /** fmt's {@code %.<precision>e}. */
    public static String e(double f, int precision) {
        if (Double.isNaN(f) || Double.isInfinite(f)) {
            return special(f);
        }
        String digits = "0";
        int point = 1;
        if (f != 0) {
            Decimal d = Decimal.of(new BigDecimal(Math.abs(f)).round(new MathContext(precision + 1, RoundingMode.HALF_EVEN)));
            digits = d.digits;
            point = d.point;
        }
        return signed(f, new Decimal(digits + "0".repeat(precision + 1 - digits.length()), point).exponential());
    }

    /** {@code strconv.FormatFloat(f, 'e', -1, 64)}. */
    public static String e(double f) {
        if (Double.isNaN(f) || Double.isInfinite(f)) {
            return special(f);
        }
        return signed(f, f == 0 ? "0e+00" : Decimal.shortest(Math.abs(f)).exponential());
    }

    /** fmt's {@code %x}, with a precision of -1 for as many digits as needed. */
    public static String x(double f, int precision) {
        if (Double.isNaN(f) || Double.isInfinite(f)) {
            return special(f);
        }
        if (f == 0) {
            return signed(f, "0x0" + (precision > 0 ? "." + "0".repeat(precision) : "") + "p+00");
        }
        long bits = Double.doubleToRawLongBits(f);
        long mantissa = bits & (1L << 52) - 1;
        int exponent = (int) (bits >>> 52 & 0x7ff) - 1023;
        if (exponent == -1023) {
            int shift = Long.numberOfLeadingZeros(mantissa) - 11;
            mantissa <<= shift;
            exponent = -1022 - shift;
        }
        mantissa |= 1L << 52;
        if (precision >= 0 && precision < 13) {
            int drop = 52 - 4 * precision;
            long half = 1L << drop - 1;
            long rest = mantissa & (1L << drop) - 1;
            mantissa >>= drop;
            if (rest > half || rest == half && (mantissa & 1) == 1) {
                mantissa++;
            }
            mantissa <<= drop;
            if (mantissa >>> 53 != 0) {
                mantissa >>= 1;
                exponent++;
            }
        }
        String digits = String.format("%013x", mantissa & (1L << 52) - 1);
        if (precision < 0) {
            digits = digits.replaceAll("0+$", "");
        } else {
            digits = precision <= 13 ? digits.substring(0, precision) : digits + "0".repeat(precision - 13);
        }
        String text = "0x1" + (digits.isEmpty() ? "" : "." + digits) + "p" + (exponent < 0 ? "-" : "+");
        return signed(f, text + (Math.abs(exponent) < 10 ? "0" : "") + Math.abs(exponent));
    }

    /** fmt's {@code %b}: the mantissa and the power of two. */
    public static String b(double f) {
        if (Double.isNaN(f) || Double.isInfinite(f)) {
            return special(f);
        }
        long bits = Double.doubleToRawLongBits(f);
        long mantissa = bits & (1L << 52) - 1;
        int exponent = (int) (bits >>> 52 & 0x7ff);
        if (exponent == 0) {
            exponent++;
        } else {
            mantissa |= 1L << 52;
        }
        exponent -= 1023 + 52;
        return signed(f, mantissa + "p" + (exponent >= 0 ? "+" : "") + exponent);
    }

    /** {@code strconv.FormatFloat(f, 'f', -1, 64)}. */
    public static String f(double f) {
        if (Double.isNaN(f) || Double.isInfinite(f)) {
            return special(f);
        }
        return signed(f, f == 0 ? "0" : Decimal.shortest(Math.abs(f)).plain());
    }

    /** fmt's {@code %.<precision>f}. */
    public static String f(double f, int precision) {
        if (Double.isNaN(f) || Double.isInfinite(f)) {
            return special(f);
        }
        return signed(f, new BigDecimal(Math.abs(f)).setScale(precision, RoundingMode.HALF_EVEN).toPlainString());
    }

    /** {@code strconv.ParseFloat(s, 64)}. Throws {@link NumberFormatException} for a syntax error or a value out of range. */
    public static double parse(String s) {
        Double special = parseSpecial(s);
        if (special != null) {
            return special;
        }
        int i = 0;
        if (i < s.length() && (s.charAt(i) == '+' || s.charAt(i) == '-')) {
            i++;
        }
        boolean hex = s.regionMatches(true, i, "0x", 0, 2);
        String number = s.indexOf('_') >= 0 ? stripUnderscores(s, i, hex) : s;
        if (hex) {
            int exponent = Math.max(number.indexOf('p'), number.indexOf('P'));
            if (exponent < 0) {
                throw syntax(s);
            }
        }
        for (int j = 0; j < number.length(); j++) {
            char c = number.charAt(j);
            boolean ok = c >= '0' && c <= '9' || c == '.' || c == '+' || c == '-'
                || (hex ? Character.digit(c, 16) >= 0 && c < 0x80 || "xXpP".indexOf(c) >= 0 : c == 'e' || c == 'E');
            if (!ok) {
                throw syntax(s);
            }
        }
        double value;
        try {
            value = Double.parseDouble(number);
        } catch (NumberFormatException e) {
            throw syntax(s);
        }
        if (Double.isInfinite(value)) {
            throw new NumberFormatException("strconv.ParseFloat: parsing " + GoStrings.quote(s) + ": value out of range");
        }
        return value;
    }

    /** A number of PromQL: an integer with Go's base prefixes (so {@code 010} is 8), else what {@link #parse} reads. */
    public static double parseLiteral(String s) {
        String digits = s.indexOf('_') >= 0 ? s.replace("_", "") : s;
        int radix = 10;
        if (digits.regionMatches(true, 0, "0x", 0, 2)) {
            radix = 16;
            digits = digits.substring(2);
        } else if (digits.length() > 1 && digits.charAt(0) == '0') {
            radix = 8;
        }
        for (int i = 0; i < digits.length(); i++) {
            char c = digits.charAt(i);
            if (c >= 0x80 || Character.digit(c, radix) < 0) {
                return parse(s);
            }
        }
        try {
            return Long.parseLong(digits, radix);
        } catch (NumberFormatException e) {
            return parse(s);
        }
    }

    /** The value of {@link #parse}, or null when Go's ParseFloat returns an error. */
    public static Double tryParse(String s) {
        try {
            return parse(s);
        } catch (NumberFormatException e) {
            return null;
        }
    }

    /** What Go's ParseFloat returns next to an error that is ignored: 0 for a syntax error, infinity for a number too large. */
    public static double parseLenient(String s) {
        try {
            return parse(s);
        } catch (NumberFormatException e) {
            boolean isTooLarge = e.getMessage() != null && e.getMessage().endsWith("value out of range");
            return !isTooLarge ? 0 : s.startsWith("-") ? Double.NEGATIVE_INFINITY : Double.POSITIVE_INFINITY;
        }
    }

    private static Double parseSpecial(String s) {
        int i = 0;
        boolean negative = false;
        if (!s.isEmpty() && (s.charAt(0) == '+' || s.charAt(0) == '-')) {
            negative = s.charAt(0) == '-';
            i = 1;
        }
        String rest = s.substring(i);
        if (rest.equalsIgnoreCase("inf") || rest.equalsIgnoreCase("infinity")) {
            return negative ? Double.NEGATIVE_INFINITY : Double.POSITIVE_INFINITY;
        }
        return i == 0 && rest.equalsIgnoreCase("nan") ? Double.NaN : null;
    }

    private static String stripUnderscores(String s, int start, boolean hex) {
        int radix = hex ? 16 : 10;
        // Go allows an underscore between the base prefix and a digit, or between two digits.
        for (int i = start; i < s.length(); i++) {
            if (s.charAt(i) == '_') {
                boolean before = hex && i == start + 2 || i > start && Character.digit(s.charAt(i - 1), radix) >= 0;
                boolean after = i + 1 < s.length() && Character.digit(s.charAt(i + 1), radix) >= 0;
                if (!before || !after) {
                    throw syntax(s);
                }
            }
        }
        return s.replace("_", "");
    }

    private static NumberFormatException syntax(String s) {
        return new NumberFormatException("strconv.ParseFloat: parsing " + GoStrings.quote(s) + ": invalid syntax");
    }
}
