package com.tracewayapp.traceway.query.text;

import java.math.BigInteger;

/** Durations as Prometheus writes them ({@code 1h30m}, {@code 5d}), in nanoseconds. */
public final class QueryDuration {
    public static final long MILLISECOND = 1_000_000L;
    public static final long SECOND = 1000 * MILLISECOND;
    public static final long MINUTE = 60 * SECOND;
    public static final long HOUR = 60 * MINUTE;
    public static final long DAY = 24 * HOUR;
    public static final long WEEK = 7 * DAY;
    public static final long YEAR = 365 * DAY;

    /** A text that is not a duration; the message is the one of {@code model.ParseDuration}. */
    public static final class InvalidException extends RuntimeException {
        public InvalidException(String message) {
            super(message, null, false, false);
        }
    }

    private QueryDuration() {}

    /** {@code model.ParseDuration}: units from the biggest to the smallest, each at most once. */
    public static long parsePrometheus(String s) {
        if (s.equals("0")) {
            return 0;
        }
        if (s.isEmpty()) {
            throw new InvalidException("empty duration string");
        }
        BigInteger total = BigInteger.ZERO;
        BigInteger max = BigInteger.valueOf(Long.MAX_VALUE);
        int lastUnit = -1;
        int i = 0;
        while (i < s.length()) {
            int start = i;
            while (i < s.length() && isDigit(s.charAt(i))) {
                i++;
            }
            if (i == start) {
                throw notValid(s);
            }
            BigInteger value = new BigInteger(s.substring(start, i));
            if (value.bitLength() > 64) {
                throw notValid(s);
            }
            start = i;
            while (i < s.length() && !isDigit(s.charAt(i))) {
                i++;
            }
            if (i == start) {
                throw notValid(s);
            }
            String unit = s.substring(start, i);
            int position = unitPosition(unit);
            if (position < 0) {
                throw new InvalidException("unknown unit " + ByteText.quote(unit) + " in duration " + ByteText.quote(s));
            }
            if (position <= lastUnit) {
                throw notValid(s);
            }
            lastUnit = position;
            total = total.add(value.multiply(BigInteger.valueOf(UNITS[position])));
            if (total.compareTo(max) > 0) {
                throw new InvalidException("duration out of range");
            }
        }
        return total.longValue();
    }

    /** {@code time.ParseDuration}, such as {@code -1.5h30m}; null when the text is not one. */
    public static Long tryParse(String s) {
        boolean negative = s.startsWith("-");
        int i = negative || s.startsWith("+") ? 1 : 0;
        if (s.substring(i).equals("0")) {
            return 0L;
        }
        if (i == s.length()) {
            return null;
        }
        BigInteger limit = BigInteger.ONE.shiftLeft(63);
        BigInteger total = BigInteger.ZERO;
        while (i < s.length()) {
            int start = i;
            while (i < s.length() && isDigit(s.charAt(i))) {
                i++;
            }
            String whole = s.substring(start, i);
            String fraction = "";
            if (i < s.length() && s.charAt(i) == '.') {
                start = ++i;
                while (i < s.length() && isDigit(s.charAt(i))) {
                    i++;
                }
                fraction = s.substring(start, i);
            }
            if (whole.isEmpty() && fraction.isEmpty()) {
                return null;
            }
            start = i;
            while (i < s.length() && s.charAt(i) != '.' && !isDigit(s.charAt(i))) {
                i++;
            }
            long unit = switch (s.substring(start, i)) {
                case "ns" -> 1;
                case "us", "\u00b5s", "\u03bcs" -> 1000;
                case "ms" -> MILLISECOND;
                case "s" -> SECOND;
                case "m" -> MINUTE;
                case "h" -> HOUR;
                default -> 0;
            };
            if (unit == 0) {
                return null;
            }
            BigInteger part = new BigInteger(whole.isEmpty() ? "0" : whole).multiply(BigInteger.valueOf(unit))
                .add(BigInteger.valueOf(fractionOf(fraction, unit)));
            // Go adds in 64 bits, so two halves of its range make nothing.
            total = total.add(part).clearBit(Long.SIZE);
            if (part.compareTo(limit) > 0 || total.compareTo(limit) > 0) {
                return null;
            }
        }
        if (!negative && total.equals(limit)) {
            return null;
        }
        return negative ? total.negate().longValue() : total.longValue();
    }

    /** Digits past what a long holds are ignored, and the rest goes through a double, as in Go. */
    private static long fractionOf(String digits, long unit) {
        long value = 0;
        double scale = 1;
        for (int i = 0; i < digits.length() && value <= Long.MAX_VALUE / 10; i++) {
            long next = value * 10 + digits.charAt(i) - '0';
            if (next < 0) {
                break;
            }
            value = next;
            scale *= 10;
        }
        return value == 0 ? 0 : (long) (value * (unit / scale));
    }

    /** {@code Duration.Seconds()}. */
    public static double seconds(long nanos) {
        return (double) (nanos / SECOND) + (double) (nanos % SECOND) / 1e9;
    }

    private static final String[] NAMES = {"y", "w", "d", "h", "m", "s", "ms"};
    private static final long[] UNITS = {YEAR, WEEK, DAY, HOUR, MINUTE, SECOND, MILLISECOND};

    private static int unitPosition(String unit) {
        for (int i = 0; i < NAMES.length; i++) {
            if (NAMES[i].equals(unit)) {
                return i;
            }
        }
        return -1;
    }

    private static boolean isDigit(char c) {
        return c >= '0' && c <= '9';
    }

    private static InvalidException notValid(String s) {
        return new InvalidException("not a valid duration string: " + ByteText.quote(s));
    }

    /** {@code model.Duration.String}. Years and weeks only appear when they divide the duration exactly. */
    public static String formatPrometheus(long nanos) {
        long ms = nanos / MILLISECOND;
        if (ms == 0) {
            return "0s";
        }
        StringBuilder out = new StringBuilder();
        if (ms < 0) {
            out.append('-');
            ms = -ms;
        }
        for (int i = 0; i < NAMES.length; i++) {
            long unit = UNITS[i] / MILLISECOND;
            boolean exact = i < 2;
            if (exact && ms % unit != 0 || ms / unit == 0) {
                continue;
            }
            out.append(ms / unit).append(NAMES[i]);
            ms %= unit;
        }
        return out.toString();
    }

    /** {@code time.Duration.String}: {@code 1h0m0s}, {@code 1.5s}, {@code 10ms}. */
    public static String format(long nanos) {
        if (nanos == 0) {
            return "0s";
        }
        BigInteger abs = BigInteger.valueOf(nanos).abs();
        String sign = nanos < 0 ? "-" : "";
        long u = abs.longValue();
        if (Long.compareUnsigned(u, SECOND) < 0) {
            if (u < 1000) {
                return sign + u + "ns";
            }
            return sign + (u < MILLISECOND ? fraction(u, 3) + "µs" : fraction(u, 6) + "ms");
        }
        long seconds = Long.divideUnsigned(u, SECOND);
        long rest = Long.remainderUnsigned(u, SECOND);
        long minutes = seconds / 60;
        StringBuilder out = new StringBuilder(sign);
        if (minutes >= 60) {
            out.append(minutes / 60).append('h');
        }
        if (minutes > 0) {
            out.append(minutes % 60).append('m');
        }
        return out.append(fraction(seconds % 60 * SECOND + rest, 9)).append('s').toString();
    }

    private static String fraction(long value, int places) {
        return new java.math.BigDecimal(BigInteger.valueOf(value), places).stripTrailingZeros().toPlainString();
    }
}
