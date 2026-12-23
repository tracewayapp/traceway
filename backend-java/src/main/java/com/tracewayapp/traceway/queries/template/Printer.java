package com.tracewayapp.traceway.queries.template;

import com.tracewayapp.traceway.queries.text.GoDuration;
import com.tracewayapp.traceway.queries.text.GoFloat;
import com.tracewayapp.traceway.queries.text.GoStrings;
import java.math.BigInteger;
import java.time.DayOfWeek;
import java.time.Month;
import java.time.format.TextStyle;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;

/** Go's {@code fmt}: Sprint, Sprintln and Sprintf without argument indexes and star widths. */
public final class Printer {
    private final StringBuilder out = new StringBuilder();
    private boolean sharp;
    private boolean zero;
    private boolean plus;
    private boolean minus;
    private boolean space;
    private boolean plusV;
    private boolean sharpV;
    /** -1 when the verb has none. */
    private int width = -1;
    private int precision = -1;

    private Printer() {}

    /** Values side by side, with a space between two that are not strings. */
    public static String print(List<Value> values) {
        Printer printer = new Printer();
        for (int i = 0; i < values.size(); i++) {
            if (i > 0 && values.get(i).type() != Type.STRING && values.get(i - 1).type() != Type.STRING) {
                printer.out.append(' ');
            }
            printer.value(values.get(i), 'v');
        }
        return printer.out.toString();
    }

    public static String println(List<Value> values) {
        Printer printer = new Printer();
        for (int i = 0; i < values.size(); i++) {
            if (i > 0) {
                printer.out.append(' ');
            }
            printer.value(values.get(i), 'v');
        }
        return printer.out.append('\n').toString();
    }

    public static String printf(String format, List<Value> values) {
        Printer printer = new Printer();
        int argument = printer.format(format, values);
        printer.extra(values.subList(argument, values.size()));
        return printer.out.toString();
    }

    private void clearFlags() {
        sharp = zero = plus = minus = space = plusV = sharpV = false;
        width = precision = -1;
    }

    private int format(String format, List<Value> values) {
        int argument = 0;
        int i = 0;
        while (true) {
            int percent = format.indexOf('%', i);
            if (percent < 0) {
                out.append(format, i, format.length());
                return argument;
            }
            out.append(format, i, percent);
            clearFlags();
            i = flags(format, percent + 1);
            int start = i;
            i = skipDigits(format, i);
            width = i > start ? number(format, start, i) : -1;
            // Go reads a precision only when something follows the dot.
            if (i + 1 < format.length() && format.charAt(i) == '.') {
                start = ++i;
                i = skipDigits(format, i);
                precision = i > start ? number(format, start, i) : 0;
            }
            if (i >= format.length()) {
                out.append("%!(NOVERB)");
                return argument;
            }
            int verb = format.codePointAt(i);
            i += Character.charCount(verb);
            if (verb == '%') {
                out.append('%');
            } else if (argument >= values.size()) {
                out.append("%!").appendCodePoint(verb).append("(MISSING)");
            } else {
                if (verb == 'v' || verb == 'w') {
                    sharpV = sharp;
                    plusV = plus;
                    sharp = plus = false;
                }
                value(values.get(argument++), verb);
            }
        }
    }

    private int flags(String format, int i) {
        for (; i < format.length(); i++) {
            switch (format.charAt(i)) {
                case '#' -> sharp = true;
                case '0' -> zero = true;
                case '+' -> plus = true;
                case '-' -> minus = true;
                case ' ' -> space = true;
                default -> {
                    return i;
                }
            }
        }
        return i;
    }

    private static int skipDigits(String s, int i) {
        while (i < s.length() && s.charAt(i) >= '0' && s.charAt(i) <= '9') {
            i++;
        }
        return i;
    }

    private static int number(String s, int from, int to) {
        return new BigInteger(s.substring(from, to)).min(BigInteger.valueOf(1_000_000)).intValue();
    }

    private void extra(List<Value> values) {
        if (values.isEmpty()) {
            return;
        }
        clearFlags();
        out.append("%!(EXTRA ");
        for (int i = 0; i < values.size(); i++) {
            if (i > 0) {
                out.append(", ");
            }
            typed(values.get(i));
        }
        out.append(')');
    }

    private void typed(Value value) {
        if (value.isNil()) {
            out.append("<nil>");
            return;
        }
        out.append(value.type()).append('=');
        value(value, 'v');
    }

    private void badVerb(Value value, int verb) {
        out.append("%!").appendCodePoint(verb).append('(');
        typed(value);
        out.append(')');
    }

    private void value(Value value, int verb) {
        if (value.isNil()) {
            if (verb == 'T' || verb == 'v') {
                pad("<nil>");
            } else {
                badVerb(value, verb);
            }
            return;
        }
        if (verb == 'T') {
            text(value.type().toString());
            return;
        }
        if (verb == 'p' || verb == 'w') {
            badVerb(value, verb);
            return;
        }
        switch (value.type()) {
            case STRING -> string(value, value.string(), verb);
            case BOOL -> {
                if (verb == 't' || verb == 'v') {
                    pad(value.data().toString());
                } else {
                    badVerb(value, verb);
                }
            }
            case INT, INT64, UINT8 -> integer(value, verb);
            case FLOAT64 -> number(value, value.number(), verb);
            case COMPLEX128 -> complex(value, verb);
            case MAP -> map(value, verb);
            case DURATION, MONTH, WEEKDAY -> {
                if (sharpV || "vsxXq".indexOf(verb) < 0) {
                    integer(value, verb);
                } else {
                    string(value, name(value), verb);
                }
            }
            default -> {
                if (verb == 'd' && value.type() == Type.TIME) {
                    // The fields of the struct: nanoseconds, seconds since year 1, and no location.
                    out.append('{');
                    integer(value.time().nanos(), 10, false, verb);
                    out.append(' ');
                    integer(value.time().seconds() - GoMoment.ZERO.seconds(), 10, false, verb);
                    out.append(" 0}");
                } else if ("vsxXq".indexOf(verb) < 0) {
                    badVerb(value, verb);
                } else {
                    string(value, value.data().toString(), verb);
                }
            }
        }
    }

    /** What the String method of a named integer returns. */
    static String name(Value value) {
        long n = value.integer();
        return switch (value.type()) {
            case DURATION -> GoDuration.format(n);
            case MONTH -> n >= 1 && n <= 12 ? Month.of((int) n).getDisplayName(TextStyle.FULL, Locale.US)
                : "%!Month(" + Long.toUnsignedString(n) + ")";
            default -> n >= 0 && n <= 6 ? DayOfWeek.of(n == 0 ? 7 : (int) n).getDisplayName(TextStyle.FULL, Locale.US)
                : "%!Weekday(" + Long.toUnsignedString(n) + ")";
        };
    }

    private void pad(String s) {
        int missing = width - s.codePointCount(0, s.length());
        if (missing <= 0) {
            out.append(s);
        } else if (minus) {
            out.append(s).repeat(' ', missing);
        } else {
            out.repeat(zero ? '0' : ' ', missing).append(s);
        }
    }

    private void padWithSpaces(String s) {
        boolean zeros = zero;
        zero = false;
        pad(s);
        zero = zeros;
    }

    private String truncated(String s) {
        return precision < 0 || precision >= s.codePointCount(0, s.length()) ? s : s.substring(0, s.offsetByCodePoints(0, precision));
    }

    private void text(String s) {
        pad(truncated(s));
    }

    private void string(Value value, String s, int verb) {
        switch (verb) {
            case 'v' -> {
                if (sharpV) {
                    quoted(s);
                } else {
                    text(s);
                }
            }
            case 's' -> text(s);
            case 'q' -> quoted(s);
            case 'x', 'X' -> hexadecimal(s, verb == 'X');
            default -> badVerb(value, verb);
        }
    }

    private void quoted(String s) {
        String shown = truncated(s);
        if (sharp && canBackquote(shown)) {
            pad("`" + shown + "`");
        } else {
            pad(plus ? ascii(GoStrings.quote(shown)) : GoStrings.quote(shown));
        }
    }

    private static boolean canBackquote(String s) {
        return GoStrings.isValidUtf8(s) && s.codePoints().noneMatch(c -> c == 0xfeff || c < ' ' && c != '\t' || c == '`' || c == 0x7f);
    }

    /** {@code strconv.QuoteToASCII} of a text that is quoted already. */
    private static String ascii(String quoted) {
        StringBuilder text = new StringBuilder();
        quoted.codePoints().forEach(c -> {
            if (c < 0x80) {
                text.append((char) c);
            } else {
                text.append(c < 0x10000 ? String.format("\\u%04x", c) : String.format("\\U%08x", c));
            }
        });
        return text.toString();
    }

    private void hexadecimal(String s, boolean upper) {
        byte[] bytes = GoStrings.toBytes(s);
        int length = precision >= 0 ? Math.min(precision, bytes.length) : bytes.length;
        StringBuilder text = new StringBuilder();
        for (int i = 0; i < length; i++) {
            if (space && i > 0) {
                text.append(' ');
            }
            if (sharp && (space || i == 0)) {
                text.append(upper ? "0X" : "0x");
            }
            text.append(String.format(upper ? "%02X" : "%02x", bytes[i] & 0xff));
        }
        pad(text.toString());
    }

    private void integer(Value value, int verb) {
        long n = value.integer();
        switch (verb) {
            case 'v' -> {
                if (sharpV && !value.type().isSigned()) {
                    boolean wasSharp = sharp;
                    sharp = true;
                    integer(n, 16, false, verb);
                    sharp = wasSharp;
                } else {
                    integer(n, 10, false, verb);
                }
            }
            case 'd' -> integer(n, 10, false, verb);
            case 'b' -> integer(n, 2, false, verb);
            case 'o', 'O' -> integer(n, 8, false, verb);
            case 'x', 'X' -> integer(n, 16, verb == 'X', verb);
            case 'c' -> pad(Character.toString(rune(n)));
            case 'q' -> {
                String quoted = GoStrings.quoteRune(rune(n));
                pad(plus ? ascii(quoted) : quoted);
            }
            case 'U' -> {
                String digits = Long.toUnsignedString(n, 16).toUpperCase(Locale.ROOT);
                String text = "U+" + "0".repeat(Math.max(0, Math.max(4, precision) - digits.length())) + digits;
                boolean shown = sharp && n >= 0 && n <= Character.MAX_CODE_POINT && GoStrings.isPrint((int) n);
                padWithSpaces(shown ? text + " '" + Character.toString((int) n) + "'" : text);
            }
            default -> badVerb(value, verb);
        }
    }

    private static int rune(long n) {
        return n < 0 || n > Character.MAX_CODE_POINT || n >= 0xd800 && n < 0xe000 ? 0xfffd : (int) n;
    }

    private void integer(long n, int radix, boolean upper, int verb) {
        if (precision == 0 && n == 0) {
            out.repeat(' ', Math.max(0, width));
            return;
        }
        String digits = BigInteger.valueOf(n).abs().toString(radix);
        if (upper) {
            digits = digits.toUpperCase(Locale.ROOT);
        }
        String sign = n < 0 ? "-" : plus ? "+" : space ? " " : "";
        int least = precision;
        if (precision < 0 && zero && !minus && width >= 0) {
            least = width - sign.length();
        }
        digits = "0".repeat(Math.max(0, least - digits.length())) + digits;
        if (sharp) {
            digits = switch (radix) {
                case 2 -> "0b" + digits;
                case 8 -> digits.charAt(0) == '0' ? digits : "0" + digits;
                case 16 -> (upper ? "0X" : "0x") + digits;
                default -> digits;
            };
        }
        padWithSpaces(sign + (verb == 'O' ? "0o" : "") + digits);
    }

    private void number(Value value, double f, int verb) {
        if ("vbgGxXfFeE".indexOf(verb) < 0) {
            badVerb(value, verb);
        } else {
            number(f, verb);
        }
    }

    private void number(double f, int verb) {
        String text = switch (verb) {
            case 'b' -> GoFloat.b(f);
            case 'x', 'X' -> GoFloat.x(f, precision);
            case 'f', 'F' -> GoFloat.f(f, precision < 0 ? 6 : precision);
            case 'e', 'E' -> GoFloat.e(f, precision < 0 ? 6 : precision);
            default -> precision < 0 ? GoFloat.g(f) : GoFloat.g(f, Math.max(1, precision));
        };
        if (verb == 'X' || verb == 'E' || verb == 'G') {
            text = text.toUpperCase(Locale.ROOT).replace("NAN", "NaN").replace("INF", "Inf");
        }
        String sign = text.startsWith("-") ? "-" : "+";
        String digits = text.startsWith("-") || text.startsWith("+") ? text.substring(1) : text;
        if (space && sign.equals("+") && !plus) {
            sign = " ";
        }
        if (!Double.isFinite(f)) {
            padWithSpaces(Double.isNaN(f) && !space && !plus ? digits : sign + digits);
            return;
        }
        if (sharp && verb != 'b') {
            digits = withPoint(digits, verb);
        }
        if (!plus && sign.equals("+")) {
            pad(digits);
        } else if (zero && !minus && width > sign.length() + digits.length()) {
            out.append(sign).repeat('0', width - sign.length() - digits.length()).append(digits);
        } else {
            pad(sign + digits);
        }
    }

    /** The {@code #} flag: always a decimal point, and for %g the trailing zeros. */
    private String withPoint(String number, int verb) {
        boolean isHex = verb == 'x' || verb == 'X';
        int wanted = "vgGx".indexOf(verb) < 0 ? 0 : precision < 0 ? 6 : precision;
        int tail = number.length();
        for (int i = 0; i < number.length(); i++) {
            char c = number.charAt(i);
            if (c == 'p' || c == 'P' || !isHex && (c == 'e' || c == 'E')) {
                tail = i;
                break;
            }
        }
        String head = number.substring(0, tail);
        boolean significant = false;
        for (int i = 0; i < head.length(); i++) {
            char c = head.charAt(i);
            if (c != '.') {
                significant |= c != '0';
                wanted -= significant ? 1 : 0;
            }
        }
        if (head.indexOf('.') < 0) {
            wanted -= head.equals("0") ? 1 : 0;
            head += ".";
        }
        return head + "0".repeat(Math.max(0, wanted)) + number.substring(tail);
    }

    private void complex(Value value, int verb) {
        if ("vbgGxXfFeE".indexOf(verb) < 0) {
            badVerb(value, verb);
            return;
        }
        Value.Complex complex = (Value.Complex) value.data();
        boolean hadPlus = plus;
        out.append('(');
        number(complex.real(), verb);
        plus = true;
        number(complex.imaginary(), verb);
        out.append("i)");
        plus = hadPlus;
    }

    private void map(Value value, int verb) {
        Map<String, String> sorted = new TreeMap<>(GoStrings::compare);
        sorted.putAll(value.map());
        out.append(sharpV ? "map[string]string{" : "map[");
        boolean first = true;
        for (Map.Entry<String, String> entry : sorted.entrySet()) {
            if (!first) {
                out.append(sharpV ? ", " : " ");
            }
            first = false;
            value(Value.of(entry.getKey()), verb);
            out.append(':');
            value(Value.of(entry.getValue()), verb);
        }
        out.append(sharpV ? '}' : ']');
    }
}
