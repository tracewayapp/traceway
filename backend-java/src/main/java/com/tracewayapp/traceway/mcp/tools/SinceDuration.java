package com.tracewayapp.traceway.mcp.tools;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.math.RoundingMode;
import java.nio.charset.StandardCharsets;
import java.util.Map;

/** Durations such as {@code 1h30m} or {@code 1.5s}, read and refused as Go's {@code time.ParseDuration} does. */
final class SinceDuration {
    static final long HOUR = 3_600_000_000_000L;

    private static final BigInteger LIMIT = BigInteger.ONE.shiftLeft(63);
    private static final Map<String, Long> UNITS = Map.of("ns", 1L, "us", 1000L, "µs", 1000L, "μs", 1000L, "ms", 1_000_000L,
            "s", 1_000_000_000L, "m", 60_000_000_000L, "h", HOUR);

    private SinceDuration() {}

    /** The duration in nanoseconds. */
    static long parse(String text) {
        boolean negative = text.startsWith("-");
        int i = negative || text.startsWith("+") ? 1 : 0;
        if (text.substring(i).equals("0")) {
            return 0;
        }
        if (i == text.length()) {
            throw invalid(text);
        }
        BigInteger total = BigInteger.ZERO;
        while (i < text.length()) {
            int start = i;
            i = digits(text, i);
            String whole = text.substring(start, i);
            String fraction = "";
            if (i < text.length() && text.charAt(i) == '.') {
                start = i + 1;
                i = digits(text, start);
                fraction = text.substring(start, i);
            }
            if (whole.isEmpty() && fraction.isEmpty()) {
                throw invalid(text);
            }
            start = i;
            while (i < text.length() && text.charAt(i) != '.' && !isDigit(text.charAt(i))) {
                i++;
            }
            if (i == start) {
                throw new IllegalArgumentException("time: missing unit in duration " + quote(text));
            }
            Long unit = UNITS.get(text.substring(start, i));
            if (unit == null) {
                throw new IllegalArgumentException("time: unknown unit " + quote(text.substring(start, i)) + " in duration " + quote(text));
            }
            total = total.add(new BigDecimal((whole.isEmpty() ? "0" : whole) + "." + (fraction.isEmpty() ? "0" : fraction))
                    .multiply(BigDecimal.valueOf(unit)).setScale(0, RoundingMode.DOWN).toBigInteger());
            if (total.compareTo(LIMIT) > 0) {
                throw invalid(text);
            }
        }
        if (!negative && total.equals(LIMIT)) {
            throw invalid(text);
        }
        return (negative ? total.negate() : total).longValueExact();
    }

    private static int digits(String text, int from) {
        int i = from;
        while (i < text.length() && isDigit(text.charAt(i))) {
            i++;
        }
        return i;
    }

    private static boolean isDigit(char c) {
        return c >= '0' && c <= '9';
    }

    private static IllegalArgumentException invalid(String text) {
        return new IllegalArgumentException("time: invalid duration " + quote(text));
    }

    /** Unlike {@code strconv.Quote}, everything but printable ASCII is written as its bytes. */
    private static String quote(String text) {
        StringBuilder quoted = new StringBuilder("\"");
        for (byte b : text.getBytes(StandardCharsets.UTF_8)) {
            if (b < ' ') {
                quoted.append("\\x%02x".formatted(b & 0xff));
            } else {
                quoted.append(b == '"' || b == '\\' ? "\\" : "").append((char) b);
            }
        }
        return quoted.append('"').toString();
    }
}
