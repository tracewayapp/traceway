package com.tracewayapp.traceway.queries.template;

import com.tracewayapp.traceway.queries.template.Token.Kind;
import com.tracewayapp.traceway.queries.text.GoFloat;
import com.tracewayapp.traceway.queries.text.GoMath;
import com.tracewayapp.traceway.queries.text.GoStrings;
import java.math.BigInteger;

/** The number constants of a template. One constant can stand for several types, by the rules of Go. */
final class Numbers {
    private static final BigInteger MAX_UNSIGNED = BigInteger.ONE.shiftLeft(64).subtract(BigInteger.ONE);

    private Numbers() {}

    /** Throws {@link NumberFormatException} with Go's message. */
    static Node.NumberText parse(Token token) {
        String text = token.text();
        if (token.kind() == Kind.CHAR_CONSTANT) {
            return character(token);
        }
        if (token.kind() == Kind.COMPLEX) {
            int sign = Math.max(text.lastIndexOf('+'), text.lastIndexOf('-'));
            if ("eEpP".indexOf(text.charAt(sign - 1)) >= 0) {
                sign = Math.max(text.lastIndexOf('+', sign - 1), text.lastIndexOf('-', sign - 1));
            }
            return complex(token, GoFloat.parse(text.substring(0, sign)), GoFloat.parse(text.substring(sign, text.length() - 1)));
        }
        if (text.endsWith("i")) {
            Double imaginary = GoFloat.tryParse(text.substring(0, text.length() - 1));
            if (imaginary != null) {
                return complex(token, 0, imaginary);
            }
        }
        BigInteger n = integer(text);
        if (n != null) {
            Long signed = n.bitLength() < 64 ? n.longValue() : null;
            boolean isUnsigned = n.signum() >= 0 && n.compareTo(MAX_UNSIGNED) <= 0 && (text.charAt(0) != '+' || n.signum() == 0);
            if (signed != null || isUnsigned) {
                double number = signed != null ? signed.doubleValue() : n.doubleValue();
                return new Node.NumberText(token.position(), text, signed, isUnsigned ? n.longValue() : null, number, null);
            }
        }
        Double number = GoFloat.tryParse(text);
        if (number == null) {
            throw new NumberFormatException("illegal number syntax: " + GoStrings.quote(text));
        }
        if (!GoStrings.containsAny(text, ".eEpP")) {
            throw new NumberFormatException("integer overflow: " + GoStrings.quote(text));
        }
        return new Node.NumberText(token.position(), text, exactLong(number), exactUnsigned(number), number, null);
    }

    private static Node.NumberText character(Token token) {
        String text = token.text();
        String value = GoStrings.unquote(text);
        if (value == null || value.isEmpty()) {
            throw new NumberFormatException("invalid syntax");
        }
        if (value.codePointCount(0, value.length()) != 1) {
            throw new NumberFormatException("malformed character constant: " + text);
        }
        long rune = value.codePointAt(0);
        return new Node.NumberText(token.position(), text, rune, rune, (double) rune, null);
    }

    private static Node.NumberText complex(Token token, double real, double imaginary) {
        Value.Complex complex = new Value.Complex(real, imaginary);
        boolean isReal = imaginary == 0;
        return new Node.NumberText(token.position(), token.text(), isReal ? exactLong(real) : null,
            isReal ? exactUnsigned(real) : null, isReal ? real : null, complex);
    }

    private static Long exactLong(double f) {
        long n = GoMath.toLong(f);
        return (double) n == f ? n : null;
    }

    private static Long exactUnsigned(double f) {
        if (f < 0 || f >= 0x1p64 || f != Math.rint(f)) {
            return null;
        }
        return new java.math.BigDecimal(f).toBigInteger().longValue();
    }

    /** {@code strconv.ParseInt(s, 0, ...)} without its range; null for a syntax error. */
    static BigInteger integer(String text) {
        int start = text.startsWith("+") || text.startsWith("-") ? 1 : 0;
        String digits = text.substring(start);
        int radix = 10;
        boolean separated = false;
        if (digits.length() > 1 && digits.charAt(0) == '0') {
            radix = switch (digits.charAt(1)) {
                case 'x', 'X' -> 16;
                case 'o', 'O' -> 8;
                case 'b', 'B' -> 2;
                default -> 0;
            };
            // An underscore may follow the prefix, and the zero of an old-style octal number is a digit.
            separated = true;
            digits = digits.substring(radix == 0 ? 1 : 2);
            radix = radix == 0 ? 8 : radix;
        }
        StringBuilder plain = new StringBuilder(digits.length());
        for (int i = 0; i < digits.length(); i++) {
            char c = digits.charAt(i);
            if (c == '_') {
                if (!separated) {
                    return null;
                }
                separated = false;
                continue;
            }
            if (c >= 0x80 || Character.digit(c, radix) < 0) {
                return null;
            }
            plain.append(c);
            separated = true;
        }
        if (plain.isEmpty() || digits.endsWith("_")) {
            return null;
        }
        BigInteger n = new BigInteger(plain.toString(), radix);
        return text.startsWith("-") ? n.negate() : n;
    }
}
