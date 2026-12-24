package com.tracewayapp.traceway.db;

import java.time.DateTimeException;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeFormatterBuilder;
import java.time.format.DateTimeParseException;
import java.time.temporal.ChronoField;

/**
 * The text formats times are stored in by the Go server, so databases move between the Go, Rust and Java servers.
 *
 * <ul>
 *   <li>{@link #goString}: what modernc.org/sqlite writes for a bound {@code time.Time} ({@code t.String()}),
 *       {@code 2026-12-23 21:07:21.61377828 +0000 UTC}. The main SQLite database uses it.</li>
 *   <li>{@link #fixedNano}: {@code 2006-01-02T15:04:05.000000000Z07:00}, the auth-token layout
 *       ({@code shared.AuthTimeLayout}) and the telemetry {@code SQLiteTime} layout.</li>
 * </ul>
 * {@link #parse} reads every format either server ever wrote.
 */
public final class SqlTimes {
    private SqlTimes() {}

    /** Go's {@code time.Time.String()} for a UTC time (no monotonic reading). */
    public static String goString(Instant t) {
        StringBuilder b = new StringBuilder(40);
        appendDateTime(b, t, ' ');
        if (t.getNano() != 0) {
            appendNanos(b, t.getNano());
            while (b.charAt(b.length() - 1) == '0') {
                b.setLength(b.length() - 1);
            }
        }
        return b.append(" +0000 UTC").toString();
    }

    /** {@code 2006-01-02T15:04:05.000000000Z}: always nine fraction digits, UTC. */
    public static String fixedNano(Instant t) {
        StringBuilder b = new StringBuilder(30);
        appendDateTime(b, t, 'T');
        appendNanos(b, t.getNano());
        return b.append('Z').toString();
    }

    private static void appendDateTime(StringBuilder b, Instant t, char separator) {
        LocalDateTime time = LocalDateTime.ofEpochSecond(t.getEpochSecond(), 0, ZoneOffset.UTC);
        if (time.getYear() < 0 || time.getYear() > 9999) {
            b.append(time.format(separator == 'T' ? DATE_T_TIME : DATE_TIME));
            return;
        }
        appendDigits(b, time.getYear(), 1000);
        appendDigits(b, time.getMonthValue(), 10, '-');
        appendDigits(b, time.getDayOfMonth(), 10, '-');
        appendDigits(b, time.getHour(), 10, separator);
        appendDigits(b, time.getMinute(), 10, ':');
        appendDigits(b, time.getSecond(), 10, ':');
    }

    private static void appendNanos(StringBuilder b, int nanos) {
        appendDigits(b, nanos, 100_000_000, '.');
    }

    private static void appendDigits(StringBuilder b, int value, int highest, char before) {
        appendDigits(b.append(before), value, highest);
    }

    /** @param highest the place of the first digit, so 1000 writes four */
    private static void appendDigits(StringBuilder b, int value, int highest) {
        for (int place = highest; place > 0; place /= 10) {
            b.append((char) ('0' + value / place % 10));
        }
    }

    private static final DateTimeFormatter DATE_TIME = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");
    private static final DateTimeFormatter DATE_T_TIME = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss");

    private static final DateTimeFormatter LOCAL = new DateTimeFormatterBuilder()
            .appendPattern("yyyy-MM-dd")
            .optionalStart().appendLiteral(' ').optionalEnd()
            .optionalStart().appendLiteral('T').optionalEnd()
            .appendPattern("HH:mm")
            .optionalStart().appendPattern(":ss").optionalEnd()
            .optionalStart().appendFraction(ChronoField.NANO_OF_SECOND, 0, 9, true).optionalEnd()
            .toFormatter();

    /** Parses any stored time: Go String(), RFC 3339, SQLite's own layouts, a bare date. Null for null/empty. */
    public static Instant parse(String s) {
        if (s == null) {
            return null;
        }
        Instant written = parseOwn(s);
        if (written != null) {
            return written;
        }
        String v = s.trim();
        if (v.isEmpty()) {
            return null;
        }
        if (v.indexOf(':') > 0 && v.matches(".*:\\d\\d(\\.\\d+)?[+-]\\d\\d$")) {
            v = v + ":00";
        }
        int m = v.indexOf(" m=");
        if (m > 0) {
            v = v.substring(0, m).trim();
        }
        // Go String(): "2006-01-02 15:04:05.999999999 -0700 MST"
        int lastSpace = v.lastIndexOf(' ');
        if (lastSpace > 0 && v.length() > 20) {
            String head = v.substring(0, lastSpace);
            int offSpace = head.lastIndexOf(' ');
            if (offSpace > 10) {
                String offset = head.substring(offSpace + 1);
                if (offset.length() == 5 && (offset.charAt(0) == '+' || offset.charAt(0) == '-')) {
                    LocalDateTime ldt = LocalDateTime.parse(head.substring(0, offSpace), LOCAL);
                    return ldt.toInstant(ZoneOffset.of(offset.substring(0, 3) + ":" + offset.substring(3)));
                }
            }
        }
        try {
            return OffsetDateTime.parse(v.replace(' ', 'T')).toInstant();
        } catch (DateTimeParseException ignored) {
            // not RFC 3339
        }
        String noZ = v.endsWith("Z") ? v.substring(0, v.length() - 1) : v;
        int plus = Math.max(noZ.lastIndexOf('+'), noZ.length() > 19 ? noZ.lastIndexOf('-') : -1);
        if (plus > 10) {
            try {
                return OffsetDateTime.parse(noZ.substring(0, plus).replace(' ', 'T') + noZ.substring(plus)).toInstant();
            } catch (DateTimeParseException ignored) {
                // fall through
            }
        }
        try {
            return LocalDateTime.parse(noZ, LOCAL).toInstant(ZoneOffset.UTC);
        } catch (DateTimeParseException ignored) {
            // fall through
        }
        try {
            return LocalDate.parse(noZ).atStartOfDay().toInstant(ZoneOffset.UTC);
        } catch (DateTimeParseException e) {
            throw new IllegalArgumentException("cannot parse time \"" + s + "\"");
        }
    }

    /** The two layouts {@link #goString} and {@link #fixedNano} write, null for any other text. */
    private static Instant parseOwn(String s) {
        int length = s.length();
        if (length < 20 || s.charAt(4) != '-' || s.charAt(7) != '-' || s.charAt(13) != ':' || s.charAt(16) != ':') {
            return null;
        }
        int end = 19;
        int nanos = 0;
        if (s.charAt(end) == '.') {
            int place = 100_000_000;
            for (end++; end < length && s.charAt(end) >= '0' && s.charAt(end) <= '9'; end++) {
                if (place == 0) {
                    return null;
                }
                nanos += (s.charAt(end) - '0') * place;
                place /= 10;
            }
            if (end == 20) {
                return null;
            }
        }
        char separator = s.charAt(10);
        boolean own = separator == 'T' && end == length - 1 && s.charAt(end) == 'Z'
                || separator == ' ' && length - end == 10 && s.endsWith(" +0000 UTC");
        int year = digits(s, 0, 4);
        int month = digits(s, 5, 2);
        int day = digits(s, 8, 2);
        int hour = digits(s, 11, 2);
        int minute = digits(s, 14, 2);
        int second = digits(s, 17, 2);
        if (!own || (year | month | day | hour | minute | second) < 0) {
            return null;
        }
        try {
            return LocalDateTime.of(year, month, day, hour, minute, second, nanos).toInstant(ZoneOffset.UTC);
        } catch (DateTimeException e) {
            return null;
        }
    }

    /** The number at a position, negative when it is not all digits. */
    private static int digits(String s, int from, int count) {
        int value = 0;
        for (int i = from; i < from + count; i++) {
            char c = s.charAt(i);
            if (c < '0' || c > '9') {
                return -1;
            }
            value = value * 10 + c - '0';
        }
        return value;
    }
}
