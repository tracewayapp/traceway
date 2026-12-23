package com.tracewayapp.traceway.oncall;

import java.time.DateTimeException;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZoneId;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Go's calendar arithmetic for on-call boundaries. */
final class Calendar {
    private Calendar() {}

    private static final Pattern DATE = Pattern.compile("(\\d{4})-(\\d{2})-(\\d{2})");
    private static final Pattern TIME = Pattern.compile("(\\d{1,2}):(\\d{2})");

    /**
     * {@code time.Date}: the wall-clock time in a zone, with Go's choice for the times a daylight saving change skips or
     * repeats (java.time picks differently).
     */
    static Instant at(LocalDate day, LocalTime time, ZoneId zone) {
        long local = day.toEpochDay() * 86400 + time.toSecondOfDay();
        return Instant.ofEpochSecond(local - offset(zone, local - offset(zone, local)));
    }

    private static long offset(ZoneId zone, long epochSecond) {
        return zone.getRules().getOffset(Instant.ofEpochSecond(epochSecond)).getTotalSeconds();
    }

    /** {@code time.Parse("2006-01-02", s)}, or null. */
    static LocalDate parseDate(String s) {
        Matcher m = DATE.matcher(s);
        try {
            return m.matches() ? LocalDate.of(Integer.parseInt(m.group(1)),
                    Integer.parseInt(m.group(2)), Integer.parseInt(m.group(3))) : null;
        } catch (DateTimeException e) {
            return null;
        }
    }

    /** {@code time.Parse("15:04", s)}, or null. The hour may have one digit. */
    static LocalTime parseTime(String s) {
        Matcher m = TIME.matcher(s);
        try {
            return m.matches() ? LocalTime.of(Integer.parseInt(m.group(1)), Integer.parseInt(m.group(2))) : null;
        } catch (DateTimeException e) {
            return null;
        }
    }
}
