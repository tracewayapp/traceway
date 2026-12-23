package com.tracewayapp.traceway.queries.template;

import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.Year;
import java.time.YearMonth;
import java.time.format.TextStyle;
import java.util.Locale;

/** Go's reference-time layouts, {@code Mon Jan 2 15:04:05 MST 2006}: {@code Time.Format} and {@code time.ParseInLocation}. */
public final class TimeLayout {
    private enum Field {
        NONE, LONG_MONTH, MONTH, NUM_MONTH, ZERO_MONTH, LONG_WEEKDAY, WEEKDAY, DAY, UNDER_DAY, ZERO_DAY, UNDER_YEAR_DAY,
        ZERO_YEAR_DAY, HOUR, HOUR12, ZERO_HOUR12, MINUTE, ZERO_MINUTE, SECOND, ZERO_SECOND, LONG_YEAR, YEAR, PM, LOWER_PM,
        ZONE_NAME,
        ISO_ZONE, ISO_SECONDS_ZONE, ISO_SHORT_ZONE, ISO_COLON_ZONE, ISO_COLON_SECONDS_ZONE,
        NUM_ZONE, NUM_SECONDS_ZONE, NUM_SHORT_ZONE, NUM_COLON_ZONE, NUM_COLON_SECONDS_ZONE,
        FRACTION_ZEROS, FRACTION_NINES;

        boolean isOffset() {
            return compareTo(ISO_ZONE) >= 0 && compareTo(NUM_COLON_SECONDS_ZONE) <= 0;
        }

        boolean writesZ() {
            return compareTo(ISO_ZONE) >= 0 && compareTo(ISO_COLON_SECONDS_ZONE) <= 0;
        }

        boolean hasColon() {
            return this == ISO_COLON_ZONE || this == NUM_COLON_ZONE || hasColonSeconds();
        }

        boolean hasColonSeconds() {
            return this == ISO_COLON_SECONDS_ZONE || this == NUM_COLON_SECONDS_ZONE;
        }

        boolean hasSeconds() {
            return this == ISO_SECONDS_ZONE || this == NUM_SECONDS_ZONE || hasColonSeconds();
        }

        boolean isShort() {
            return this == ISO_SHORT_ZONE || this == NUM_SHORT_ZONE;
        }

        boolean isFraction() {
            return this == FRACTION_ZEROS || this == FRACTION_NINES;
        }
    }

    private static final Field[] ZERO_FIELDS = {
        Field.ZERO_MONTH, Field.ZERO_DAY, Field.ZERO_HOUR12, Field.ZERO_MINUTE, Field.ZERO_SECOND, Field.YEAR
    };
    private static final Object[][] OFFSETS = {
        {"-070000", Field.NUM_SECONDS_ZONE}, {"-07:00:00", Field.NUM_COLON_SECONDS_ZONE}, {"-0700", Field.NUM_ZONE},
        {"-07:00", Field.NUM_COLON_ZONE}, {"-07", Field.NUM_SHORT_ZONE}, {"Z070000", Field.ISO_SECONDS_ZONE},
        {"Z07:00:00", Field.ISO_COLON_SECONDS_ZONE}, {"Z0700", Field.ISO_ZONE}, {"Z07:00", Field.ISO_COLON_ZONE},
        {"Z07", Field.ISO_SHORT_ZONE}
    };

    /** The next field of a layout: where it starts and ends, and the digits of a fraction. */
    private record Chunk(Field field, int start, int end, int digits) {}

    private TimeLayout() {}

    private static Chunk nextChunk(String layout, int from) {
        for (int i = from; i < layout.length(); i++) {
            Chunk chunk = chunkAt(layout, i);
            if (chunk != null) {
                return chunk;
            }
        }
        return new Chunk(Field.NONE, layout.length(), layout.length(), 0);
    }

    private static Chunk chunkAt(String s, int i) {
        switch (s.charAt(i)) {
            case 'J' -> {
                if (s.startsWith("January", i)) {
                    return chunk(Field.LONG_MONTH, i, 7);
                }
                if (s.startsWith("Jan", i) && !isLowerAt(s, i + 3)) {
                    return chunk(Field.MONTH, i, 3);
                }
            }
            case 'M' -> {
                if (s.startsWith("Monday", i)) {
                    return chunk(Field.LONG_WEEKDAY, i, 6);
                }
                if (s.startsWith("Mon", i) && !isLowerAt(s, i + 3)) {
                    return chunk(Field.WEEKDAY, i, 3);
                }
                if (s.startsWith("MST", i)) {
                    return chunk(Field.ZONE_NAME, i, 3);
                }
            }
            case '0' -> {
                char next = i + 1 < s.length() ? s.charAt(i + 1) : 0;
                if (next >= '1' && next <= '6') {
                    return chunk(ZERO_FIELDS[next - '1'], i, 2);
                }
                if (s.startsWith("002", i)) {
                    return chunk(Field.ZERO_YEAR_DAY, i, 3);
                }
            }
            case '1' -> {
                return s.startsWith("15", i) ? chunk(Field.HOUR, i, 2) : chunk(Field.NUM_MONTH, i, 1);
            }
            case '2' -> {
                return s.startsWith("2006", i) ? chunk(Field.LONG_YEAR, i, 4) : chunk(Field.DAY, i, 1);
            }
            case '_' -> {
                if (s.startsWith("_2006", i)) {
                    return chunk(Field.LONG_YEAR, i + 1, 4);
                }
                if (s.startsWith("_2", i)) {
                    return chunk(Field.UNDER_DAY, i, 2);
                }
                if (s.startsWith("__2", i)) {
                    return chunk(Field.UNDER_YEAR_DAY, i, 3);
                }
            }
            case '3' -> {
                return chunk(Field.HOUR12, i, 1);
            }
            case '4' -> {
                return chunk(Field.MINUTE, i, 1);
            }
            case '5' -> {
                return chunk(Field.SECOND, i, 1);
            }
            case 'P' -> {
                if (s.startsWith("PM", i)) {
                    return chunk(Field.PM, i, 2);
                }
            }
            case 'p' -> {
                if (s.startsWith("pm", i)) {
                    return chunk(Field.LOWER_PM, i, 2);
                }
            }
            case '-', 'Z' -> {
                for (Object[] offset : OFFSETS) {
                    if (s.startsWith((String) offset[0], i)) {
                        return chunk((Field) offset[1], i, ((String) offset[0]).length());
                    }
                }
            }
            case '.', ',' -> {
                char digit = i + 1 < s.length() ? s.charAt(i + 1) : 0;
                if (digit == '0' || digit == '9') {
                    int end = i + 1;
                    while (end < s.length() && s.charAt(end) == digit) {
                        end++;
                    }
                    if (!isDigitAt(s, end)) {
                        return new Chunk(digit == '0' ? Field.FRACTION_ZEROS : Field.FRACTION_NINES, i, end, end - i - 1);
                    }
                }
            }
            default -> { }
        }
        return null;
    }

    private static Chunk chunk(Field field, int start, int length) {
        return new Chunk(field, start, start + length, 0);
    }

    private static boolean isLowerAt(String s, int i) {
        return i < s.length() && s.charAt(i) >= 'a' && s.charAt(i) <= 'z';
    }

    private static boolean isDigitAt(String s, int i) {
        return i < s.length() && s.charAt(i) >= '0' && s.charAt(i) <= '9';
    }

    public static String format(GoMoment time, String layout) {
        OffsetDateTime t = time.dateTime();
        StringBuilder out = new StringBuilder(layout.length() + 10);
        int from = 0;
        while (true) {
            Chunk chunk = nextChunk(layout, from);
            out.append(layout, from, chunk.start);
            if (chunk.field == Field.NONE) {
                return out.toString();
            }
            from = chunk.end;
            append(out, chunk, layout.charAt(chunk.start), t, time);
        }
    }

    private static void append(StringBuilder out, Chunk chunk, char separator, OffsetDateTime t, GoMoment time) {
        int hour12 = t.getHour() % 12 == 0 ? 12 : t.getHour() % 12;
        switch (chunk.field) {
            case YEAR -> number(out, Math.abs(t.getYear()) % 100, 2);
            case LONG_YEAR -> number(out, t.getYear(), 4);
            case MONTH -> out.append(t.getMonth().getDisplayName(TextStyle.SHORT, Locale.US));
            case LONG_MONTH -> out.append(t.getMonth().getDisplayName(TextStyle.FULL, Locale.US));
            case NUM_MONTH -> out.append(t.getMonthValue());
            case ZERO_MONTH -> number(out, t.getMonthValue(), 2);
            case WEEKDAY -> out.append(t.getDayOfWeek().getDisplayName(TextStyle.SHORT, Locale.US));
            case LONG_WEEKDAY -> out.append(t.getDayOfWeek().getDisplayName(TextStyle.FULL, Locale.US));
            case DAY -> out.append(t.getDayOfMonth());
            case UNDER_DAY -> out.append(String.format("%2d", t.getDayOfMonth()));
            case ZERO_DAY -> number(out, t.getDayOfMonth(), 2);
            case UNDER_YEAR_DAY -> out.append(String.format("%3d", t.getDayOfYear()));
            case ZERO_YEAR_DAY -> number(out, t.getDayOfYear(), 3);
            case HOUR -> number(out, t.getHour(), 2);
            case HOUR12 -> out.append(hour12);
            case ZERO_HOUR12 -> number(out, hour12, 2);
            case MINUTE -> out.append(t.getMinute());
            case ZERO_MINUTE -> number(out, t.getMinute(), 2);
            case SECOND -> out.append(t.getSecond());
            case ZERO_SECOND -> number(out, t.getSecond(), 2);
            case PM -> out.append(t.getHour() >= 12 ? "PM" : "AM");
            case LOWER_PM -> out.append(t.getHour() >= 12 ? "pm" : "am");
            case ZONE_NAME -> {
                String name = time.abbreviation();
                if (name.isEmpty()) {
                    offset(out, Field.NUM_ZONE, time.offset());
                } else {
                    out.append(name);
                }
            }
            case FRACTION_ZEROS, FRACTION_NINES -> fraction(out, chunk, separator, time.nanos());
            default -> offset(out, chunk.field, time.offset());
        }
    }

    private static void number(StringBuilder out, int value, int width) {
        if (value < 0) {
            out.append('-');
        }
        String digits = Integer.toString(Math.abs(value));
        out.repeat('0', Math.max(0, width - digits.length())).append(digits);
    }

    private static void fraction(StringBuilder out, Chunk chunk, char separator, int nanos) {
        boolean trims = chunk.field == Field.FRACTION_NINES;
        if (trims && nanos == 0) {
            return;
        }
        String digits = String.format("%09d", nanos).substring(0, Math.min(9, chunk.digits));
        if (trims) {
            digits = digits.replaceAll("0+$", "");
        }
        if (!digits.isEmpty()) {
            out.append(separator).append(digits);
        }
    }

    private static void offset(StringBuilder out, Field field, int seconds) {
        if (seconds == 0 && field.writesZ()) {
            out.append('Z');
            return;
        }
        int minutes = seconds / 60;
        out.append(minutes < 0 ? '-' : '+');
        minutes = Math.abs(minutes);
        number(out, minutes / 60, 2);
        if (field.hasColon()) {
            out.append(':');
        }
        if (!field.isShort()) {
            number(out, minutes % 60, 2);
        }
        if (field.hasSeconds()) {
            if (field.hasColonSeconds()) {
                out.append(':');
            }
            number(out, Math.abs(seconds) % 60, 2);
        }
    }

    /** {@code time.ParseInLocation}, null when the text does not fit the layout. */
    public static GoMoment parse(String layout, String text, GoMoment.Location location) {
        try {
            return new Reader(layout, text, location).read();
        } catch (Mismatch | java.time.DateTimeException e) {
            return null;
        }
    }

    private static final class Mismatch extends RuntimeException {
        Mismatch() {
            super(null, null, false, false);
        }
    }

    private static final class Reader {
        private final String layout;
        private final String text;
        private final GoMoment.Location location;
        private int at;
        private int year;
        private int month = -1;
        private int day = -1;
        private int yearDay = -1;
        private int hour;
        private int minute;
        private int second;
        private int nanos;
        /** Null, AM or PM. */
        private Boolean afternoon;
        private boolean utc;
        private Integer offset;
        private String zoneName;

        Reader(String layout, String text, GoMoment.Location location) {
            this.layout = layout;
            this.text = text;
            this.location = location;
        }

        GoMoment read() {
            int from = 0;
            while (true) {
                Chunk chunk = nextChunk(layout, from);
                skip(layout.substring(from, chunk.start));
                if (chunk.field == Field.NONE) {
                    require(at == text.length());
                    return result();
                }
                from = chunk.end;
                field(chunk, from);
            }
        }

        private static void require(boolean ok) {
            if (!ok) {
                throw new Mismatch();
            }
        }

        /** Matches the text between fields; a run of spaces equals any other. */
        private void skip(String prefix) {
            int i = 0;
            while (i < prefix.length()) {
                if (prefix.charAt(i) == ' ') {
                    require(at >= text.length() || text.charAt(at) == ' ');
                    while (i < prefix.length() && prefix.charAt(i) == ' ') {
                        i++;
                    }
                    while (at < text.length() && text.charAt(at) == ' ') {
                        at++;
                    }
                    continue;
                }
                require(at < text.length() && text.charAt(at) == prefix.charAt(i));
                i++;
                at++;
            }
        }

        private String take(int length) {
            require(at + length <= text.length());
            at += length;
            return text.substring(at - length, at);
        }

        private static int digits(String s) {
            int start = s.startsWith("+") || s.startsWith("-") ? 1 : 0;
            require(s.length() > start && s.chars().skip(start).allMatch(c -> c >= '0' && c <= '9'));
            return Integer.parseInt(s);
        }

        /** Up to {@code most} digits; exactly that many when fixed. */
        private int number(int most, boolean fixed) {
            int start = at;
            while (at - start < most && isDigitAt(text, at)) {
                at++;
            }
            require(at > start && (!fixed || at - start == most));
            return Integer.parseInt(text.substring(start, at));
        }

        private int number(int most, boolean fixed, int min, int max) {
            int n = number(most, fixed);
            require(n >= min && n <= max);
            return n;
        }

        private int name(boolean isMonth, TextStyle style) {
            for (int i = 1; i <= (isMonth ? 12 : 7); i++) {
                String name = isMonth ? java.time.Month.of(i).getDisplayName(style, Locale.US)
                    : java.time.DayOfWeek.of(i).getDisplayName(style, Locale.US);
                if (text.regionMatches(true, at, name, 0, name.length())) {
                    at += name.length();
                    return i;
                }
            }
            throw new Mismatch();
        }

        private void skipOneSpace() {
            if (at < text.length() && text.charAt(at) == ' ') {
                at++;
            }
        }

        private void field(Chunk chunk, int next) {
            switch (chunk.field) {
                case YEAR -> {
                    int n = digits(take(2));
                    year = n + (n >= 69 ? 1900 : 2000);
                }
                case LONG_YEAR -> {
                    require(isDigitAt(text, at));
                    year = digits(take(4));
                }
                case MONTH -> month = name(true, TextStyle.SHORT);
                case LONG_MONTH -> month = name(true, TextStyle.FULL);
                case NUM_MONTH, ZERO_MONTH -> month = number(2, chunk.field == Field.ZERO_MONTH, 1, 12);
                case WEEKDAY -> name(false, TextStyle.SHORT);
                case LONG_WEEKDAY -> name(false, TextStyle.FULL);
                case DAY, UNDER_DAY, ZERO_DAY -> {
                    if (chunk.field == Field.UNDER_DAY) {
                        skipOneSpace();
                    }
                    day = number(2, chunk.field == Field.ZERO_DAY);
                }
                case UNDER_YEAR_DAY, ZERO_YEAR_DAY -> {
                    if (chunk.field == Field.UNDER_YEAR_DAY) {
                        skipOneSpace();
                        skipOneSpace();
                    }
                    yearDay = number(3, chunk.field == Field.ZERO_YEAR_DAY);
                }
                case HOUR -> hour = number(2, false, 0, 23);
                case HOUR12, ZERO_HOUR12 -> hour = number(2, chunk.field == Field.ZERO_HOUR12, 0, 12);
                case MINUTE, ZERO_MINUTE -> minute = number(2, chunk.field == Field.ZERO_MINUTE, 0, 59);
                case SECOND, ZERO_SECOND -> {
                    second = number(2, chunk.field == Field.ZERO_SECOND, 0, 59);
                    // A fraction may follow the seconds even when the layout has none.
                    if (startsFraction() && !nextChunk(layout, next).field.isFraction()) {
                        fraction(fractionDigits());
                    }
                }
                case PM, LOWER_PM -> {
                    String half = take(2);
                    boolean upper = chunk.field == Field.PM;
                    require(half.equals(upper ? "PM" : "pm") || half.equals(upper ? "AM" : "am"));
                    afternoon = half.charAt(0) == (upper ? 'P' : 'p');
                }
                case ZONE_NAME -> zoneName();
                case FRACTION_ZEROS -> {
                    require(at + 1 + chunk.digits <= text.length() && isSeparator(text.charAt(at)));
                    fraction(chunk.digits);
                }
                case FRACTION_NINES -> {
                    if (startsFraction()) {
                        fraction(fractionDigits());
                    }
                }
                default -> offset(chunk.field);
            }
        }

        private static boolean isSeparator(char c) {
            return c == '.' || c == ',';
        }

        private boolean startsFraction() {
            return at + 1 < text.length() && isSeparator(text.charAt(at)) && isDigitAt(text, at + 1);
        }

        private int fractionDigits() {
            int end = at + 1;
            while (isDigitAt(text, end)) {
                end++;
            }
            return end - at - 1;
        }

        private void fraction(int count) {
            String digits = take(1 + count).substring(1);
            digits = digits.substring(0, Math.min(9, digits.length()));
            int value = digits(digits);
            require(value >= 0);
            for (int i = digits.length(); i < 9; i++) {
                value *= 10;
            }
            nanos = value;
        }

        private void offset(Field field) {
            if (field.writesZ() && at < text.length() && text.charAt(at) == 'Z') {
                at++;
                utc = true;
                return;
            }
            String s = take((field.isShort() ? 3 : 5) + (field.hasColon() ? 1 : 0) + (field.hasSeconds() ? 2 : 0)
                + (field.hasColonSeconds() ? 1 : 0));
            if (field.hasColon()) {
                require(s.charAt(3) == ':' && (!field.hasColonSeconds() || s.charAt(6) == ':'));
                s = s.replace(":", "");
            }
            require((s.charAt(0) == '+' || s.charAt(0) == '-') && s.chars().skip(1).allMatch(c -> c >= '0' && c <= '9'));
            int hours = Integer.parseInt(s.substring(1, 3));
            int minutes = s.length() > 3 ? Integer.parseInt(s.substring(3, 5)) : 0;
            int seconds = s.length() > 5 ? Integer.parseInt(s.substring(5, 7)) : 0;
            require(hours <= 24 && minutes <= 60 && seconds <= 60);
            int total = (hours * 60 + minutes) * 60 + seconds;
            offset = s.charAt(0) == '-' ? -total : total;
        }

        private void zoneName() {
            if (text.startsWith("UTC", at)) {
                at += 3;
                utc = true;
                return;
            }
            zoneName = take(zoneNameLength());
        }

        /** The length of what looks like a zone abbreviation. */
        private int zoneNameLength() {
            String rest = text.substring(at);
            require(rest.length() >= 3);
            if (rest.startsWith("ChST") || rest.startsWith("MeST")) {
                return 4;
            }
            if (rest.startsWith("GMT")) {
                return 3 + signedOffsetLength(rest.substring(3));
            }
            if (rest.charAt(0) == '+' || rest.charAt(0) == '-') {
                int length = signedOffsetLength(rest);
                require(length > 0);
                return length;
            }
            int upper = 0;
            while (upper < 6 && upper < rest.length() && rest.charAt(upper) >= 'A' && rest.charAt(upper) <= 'Z') {
                upper++;
            }
            require(upper == 3 || upper == 4 && (rest.charAt(3) == 'T' || rest.startsWith("WITA"))
                || upper == 5 && rest.charAt(4) == 'T');
            return upper;
        }

        private static int signedOffsetLength(String s) {
            if (s.isEmpty() || s.charAt(0) != '+' && s.charAt(0) != '-') {
                return 0;
            }
            int end = 1;
            int value = 0;
            while (isDigitAt(s, end)) {
                value = Math.min(value * 10 + s.charAt(end) - '0', 1000);
                end++;
            }
            return end == 1 || value > 23 ? 0 : end;
        }

        private GoMoment result() {
            if (Boolean.TRUE.equals(afternoon) && hour < 12) {
                hour += 12;
            } else if (Boolean.FALSE.equals(afternoon) && hour == 12) {
                hour = 0;
            }
            if (yearDay >= 0) {
                require(yearDay >= 1 && yearDay <= (Year.isLeap(year) ? 366 : 365));
                java.time.LocalDate date = java.time.LocalDate.ofYearDay(year, yearDay);
                require((month < 0 || month == date.getMonthValue()) && (day < 0 || day == date.getDayOfMonth()));
                month = date.getMonthValue();
                day = date.getDayOfMonth();
            }
            month = month < 0 ? 1 : month;
            day = day < 0 ? 1 : day;
            require(day >= 1 && day <= YearMonth.of(year, month).lengthOfMonth());
            LocalDateTime local = LocalDateTime.of(year, month, day, hour, minute, second, nanos);
            if (utc) {
                return GoMoment.at(local, GoMoment.UTC);
            }
            if (offset != null && offset != -1) {
                return withOffset(local);
            }
            if (zoneName != null) {
                return withZoneName(local);
            }
            return GoMoment.at(local, location);
        }

        private GoMoment withOffset(LocalDateTime local) {
            GoMoment there = GoMoment.at(local, GoMoment.UTC);
            GoMoment moment = new GoMoment(there.seconds() - offset, nanos, location);
            boolean isLocal = moment.offset() == offset && (zoneName == null || moment.abbreviation().equals(zoneName));
            return isLocal ? moment : moment.in(GoMoment.Location.fixed(zoneName == null ? "" : zoneName, offset));
        }

        private GoMoment withZoneName(LocalDateTime local) {
            GoMoment there = GoMoment.at(local, GoMoment.UTC);
            Integer known = location.offsetOf(zoneName, there.seconds());
            if (known != null) {
                return new GoMoment(there.seconds() - known, nanos, location);
            }
            int hours = zoneName.length() > 3 && zoneName.startsWith("GMT") ? Integer.parseInt(zoneName.substring(3)) : 0;
            return there.in(GoMoment.Location.fixed(zoneName, hours * 3600));
        }
    }
}
