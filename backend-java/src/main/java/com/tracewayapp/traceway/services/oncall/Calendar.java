package com.tracewayapp.traceway.services.oncall;

import java.time.DateTimeException;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZoneId;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** The dates and wall-clock times that on-call shifts change at. */
final class Calendar {
    static final long SECONDS_PER_DAY = 86400;

    private Calendar() {}

    /** Monday is 1, Sunday 7. */
    static boolean isWeekday(int day) {
        return day >= 1 && day <= 7;
    }

    private static final Pattern DATE = Pattern.compile("(\\d{4})-(\\d{2})-(\\d{2})");
    private static final Pattern TIME = Pattern.compile("(\\d{1,2}):(\\d{2})");

    /**
     * The instant of a wall-clock time in a zone. A time that a daylight saving change skips or repeats is read differently
     * than by {@link java.time.ZonedDateTime}, because schedules have always changed hands at that instant.
     */
    static Instant at(LocalDate day, LocalTime time, ZoneId zone) {
        long local = day.toEpochDay() * SECONDS_PER_DAY + time.toSecondOfDay();
        return Instant.ofEpochSecond(local - offset(zone, local - offset(zone, local)));
    }

    private static long offset(ZoneId zone, long epochSecond) {
        return zone.getRules().getOffset(Instant.ofEpochSecond(epochSecond)).getTotalSeconds();
    }

    /** A date such as {@code 2026-01-31}, or null. */
    static LocalDate parseDate(String s) {
        Matcher m = DATE.matcher(s);
        try {
            return m.matches() ? LocalDate.of(Integer.parseInt(m.group(1)),
                    Integer.parseInt(m.group(2)), Integer.parseInt(m.group(3))) : null;
        } catch (DateTimeException e) {
            return null;
        }
    }

    /** A time such as {@code 9:00} or {@code 09:00}, or null. */
    static LocalTime parseTime(String s) {
        Matcher m = TIME.matcher(s);
        try {
            return m.matches() ? LocalTime.of(Integer.parseInt(m.group(1)), Integer.parseInt(m.group(2))) : null;
        } catch (DateTimeException e) {
            return null;
        }
    }
}
