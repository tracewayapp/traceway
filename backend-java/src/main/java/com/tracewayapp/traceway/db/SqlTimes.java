package com.tracewayapp.traceway.db;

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

    private static final DateTimeFormatter DATE_TIME = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");

    /** Go's {@code time.Time.String()} for a UTC time (no monotonic reading). */
    public static String goString(Instant t) {
        OffsetDateTime o = t.atOffset(ZoneOffset.UTC);
        StringBuilder b = new StringBuilder(o.format(DATE_TIME));
        appendFraction(b, o.getNano());
        b.append(" +0000 UTC");
        return b.toString();
    }

    /** {@code 2006-01-02T15:04:05.000000000Z}: always nine fraction digits, UTC. */
    public static String fixedNano(Instant t) {
        OffsetDateTime o = t.atOffset(ZoneOffset.UTC);
        return o.format(DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss")) + String.format(".%09dZ", o.getNano());
    }

    private static void appendFraction(StringBuilder b, int nanos) {
        if (nanos == 0) {
            return;
        }
        String frac = String.format("%09d", nanos);
        int end = frac.length();
        while (end > 0 && frac.charAt(end - 1) == '0') {
            end--;
        }
        b.append('.').append(frac, 0, end);
    }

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
}
