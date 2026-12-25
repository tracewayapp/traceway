package com.tracewayapp.traceway.repositories.telemetry.sql;

import com.tracewayapp.traceway.db.SqlTimes;
import java.time.Instant;
import java.time.LocalDate;

/** Reads the times of the SQLite telemetry store. Rows come by the million, so its fixed layout is read digit by digit. */
public final class StoredTimes {
    private static final long NANOS = 1_000_000_000L;
    /** {@code 2006-01-02T15:04:05.000000000Z}. */
    private static final int LENGTH = 30;

    private StoredTimes() {}

    public static long epochMillis(String text) {
        return Math.floorDiv(epochNanos(text), 1_000_000L);
    }

    public static long epochNanos(String text) {
        if (text.length() != LENGTH || text.charAt(LENGTH - 1) != 'Z' || text.charAt(19) != '.') {
            Instant time = SqlTimes.parse(text);
            return time.getEpochSecond() * NANOS + time.getNano();
        }
        long days = LocalDate.of(number(text, 0, 4), number(text, 5, 7), number(text, 8, 10)).toEpochDay();
        long seconds = days * 86_400 + number(text, 11, 13) * 3600L + number(text, 14, 16) * 60L + number(text, 17, 19);
        return seconds * NANOS + number(text, 20, 29);
    }

    private static int number(String text, int from, int to) {
        int value = 0;
        for (int i = from; i < to; i++) {
            value = value * 10 + text.charAt(i) - '0';
        }
        return value;
    }
}
