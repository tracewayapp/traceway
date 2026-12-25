package com.tracewayapp.traceway.json;

import java.nio.charset.StandardCharsets;
import java.time.DateTimeException;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;

/** Reads RFC 3339 times as Go's {@code time.Time} does in JSON, with its messages about the ones it refuses. */
final class JsonTimes {
    private static final String LAYOUT = "2006-01-02T15:04:05Z07:00";

    private final String text;
    private int next;

    private JsonTimes(String text) {
        this.text = text;
    }

    static OffsetDateTime parse(String text) {
        return new JsonTimes(text).read();
    }

    private OffsetDateTime read() {
        for (int i = 0; i < 4; i++) {
            if (!isDigit(i)) {
                throw expected(0, "2006");
            }
        }
        int year = Integer.parseInt(text.substring(0, 4));
        next = 4;
        separator('-');
        int month = number(true, "01");
        if (month < 1 || month > 12) {
            throw outOfRange("month");
        }
        separator('-');
        int day = number(true, "02");
        separator('T');
        int hour = number(false, "15");
        if (hour > 23) {
            throw outOfRange("hour");
        }
        separator(':');
        int minute = number(true, "04");
        if (minute > 59) {
            throw outOfRange("minute");
        }
        separator(':');
        int second = number(true, "05");
        if (second > 59) {
            throw outOfRange("second");
        }
        int nanos = fraction();
        int offset = offset();
        if (next < text.length()) {
            throw new IllegalArgumentException("parsing time " + quote(text) + ": extra text: "
                    + quote(text.substring(next)));
        }
        try {
            LocalDateTime local = LocalDateTime.of(year, month, day, hour, minute, second, nanos);
            // Go takes offsets of up to a day. Java ends at 18 hours, so past that the moment is kept and the offset is not.
            return Math.abs(offset) <= ZoneOffset.MAX.getTotalSeconds() ? local.atOffset(ZoneOffset.ofTotalSeconds(offset))
                    : local.minusSeconds(offset).atOffset(ZoneOffset.UTC);
        } catch (DateTimeException e) {
            throw outOfRange("day");
        }
    }

    private boolean isDigit(int at) {
        return at < text.length() && text.charAt(at) >= '0' && text.charAt(at) <= '9';
    }

    private void separator(char c) {
        if (next >= text.length() || text.charAt(next) != c) {
            throw expected(next, String.valueOf(c));
        }
        next++;
    }

    private int number(boolean twoDigits, String part) {
        if (!isDigit(next) || (twoDigits && !isDigit(next + 1))) {
            throw expected(next, part);
        }
        int value = text.charAt(next++) - '0';
        return isDigit(next) ? value * 10 + text.charAt(next++) - '0' : value;
    }

    private int fraction() {
        if (next >= text.length() || (text.charAt(next) != '.' && text.charAt(next) != ',') || !isDigit(next + 1)) {
            return 0;
        }
        next++;
        int nanos = 0;
        int digits = 0;
        for (; isDigit(next); next++) {
            if (digits < 9) {
                nanos = nanos * 10 + text.charAt(next) - '0';
                digits++;
            }
        }
        for (; digits < 9; digits++) {
            nanos *= 10;
        }
        return nanos;
    }

    /** In seconds. */
    private int offset() {
        if (next < text.length() && text.charAt(next) == 'Z') {
            next++;
            return 0;
        }
        int start = next;
        boolean shaped = text.length() >= start + 6 && (text.charAt(start) == '+' || text.charAt(start) == '-')
                && text.charAt(start + 3) == ':' && isDigit(start + 1) && isDigit(start + 2) && isDigit(start + 4) && isDigit(start + 5);
        if (!shaped) {
            throw expected(start, "Z07:00");
        }
        int hours = Integer.parseInt(text.substring(start + 1, start + 3));
        int minutes = Integer.parseInt(text.substring(start + 4, start + 6));
        if (hours > 24) {
            throw outOfRange("time zone offset hour");
        }
        if (minutes > 60) {
            throw outOfRange("time zone offset minute");
        }
        next += 6;
        int seconds = (hours * 60 + minutes) * 60;
        return text.charAt(start) == '-' ? -seconds : seconds;
    }

    private IllegalArgumentException expected(int at, String part) {
        return new IllegalArgumentException("parsing time " + quote(text) + " as " + quote(LAYOUT) + ": cannot parse "
                + quote(text.substring(at)) + " as " + quote(part));
    }

    private IllegalArgumentException outOfRange(String part) {
        return new IllegalArgumentException("parsing time " + quote(text) + ": " + part + " out of range");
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
