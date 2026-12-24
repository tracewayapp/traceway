package com.tracewayapp.traceway.util;

import java.math.BigDecimal;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

/** The parts of Go's {@code strings} package whose rules differ from {@link String}. */
public final class GoStrings {
    private GoStrings() {}

    /** {@code strings.TrimSpace}: Unicode White_Space, which includes the no-break spaces. */
    public static String trimSpace(String s) {
        int start = 0;
        int end = s.length();
        while (start < end && isSpace(s.charAt(start))) {
            start++;
        }
        while (end > start && isSpace(s.charAt(end - 1))) {
            end--;
        }
        return s.substring(start, end);
    }

    /** {@code strings.ToLower}: one character at a time, without Java's special cases for a final sigma or a dotted I. */
    public static String toLower(String s) {
        StringBuilder out = new StringBuilder(s.length());
        s.codePoints().map(Character::toLowerCase).forEach(out::appendCodePoint);
        return out.toString();
    }

    /** {@code unicode.IsSpace}. */
    public static boolean isSpace(char c) {
        return switch (c) {
            case '\t', '\n', 0x0B, '\f', '\r', ' ', 0x85, 0xA0, 0x1680, 0x2028, 0x2029, 0x202F, 0x205F, 0x3000 -> true;
            default -> c >= 0x2000 && c <= 0x200A;
        };
    }

    /** {@code strings.TrimRight(s, cutset)} for one character. */
    public static String trimRight(String s, char c) {
        return trimRight(s, String.valueOf(c));
    }

    /** {@code strings.TrimRight}. */
    public static String trimRight(String s, String cutset) {
        int end = s.length();
        while (end > 0 && cutset.indexOf(s.charAt(end - 1)) >= 0) {
            end--;
        }
        return s.substring(0, end);
    }

    /** {@code strings.Fields}. */
    public static List<String> fields(String s) {
        List<String> out = new ArrayList<>();
        int start = -1;
        for (int i = 0; i < s.length(); i++) {
            if (isSpace(s.charAt(i))) {
                if (start >= 0) {
                    out.add(s.substring(start, i));
                    start = -1;
                }
            } else if (start < 0) {
                start = i;
            }
        }
        if (start >= 0) {
            out.add(s.substring(start));
        }
        return out;
    }

    /** The UTF-8 length, which is what Go's {@code len(s)} counts. */
    public static int utf8Length(String s) {
        int bytes = 0;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c < 0x80) {
                bytes++;
            } else if (c < 0x800) {
                bytes += 2;
            } else if (Character.isHighSurrogate(c) && i + 1 < s.length() && Character.isLowSurrogate(s.charAt(i + 1))) {
                bytes += 4;
                i++;
            } else {
                bytes += 3;
            }
        }
        return bytes;
    }

    /**
     * {@code s[:max]} on the UTF-8 bytes. A character cut in half reads as one U+FFFD per remaining byte, which is how Go
     * writes such a string to JSON.
     */
    public static String truncateUtf8(String s, int max) {
        int bytes = 0;
        for (int i = 0; i < s.length(); ) {
            int width = Character.charCount(s.codePointAt(i));
            int size = utf8Length(s.substring(i, i + width));
            if (bytes + size > max) {
                return s.substring(0, i) + "\uFFFD".repeat(max - bytes);
            }
            bytes += size;
            i += width;
        }
        return s;
    }

    /** Whether {@code strconv.ParseBool} reads the text as true; false for anything it refuses. */
    public static boolean parseBool(String s) {
        return switch (s) {
            case "1", "t", "T", "true", "TRUE", "True" -> true;
            default -> false;
        };
    }

    /** {@code strconv.ParseBool}, with an answer for anything that is not a boolean. */
    public static boolean parseBool(String s, boolean otherwise) {
        return switch (s) {
            case "0", "f", "F", "false", "FALSE", "False" -> false;
            default -> otherwise || parseBool(s);
        };
    }

    /** {@code time.Duration.String()} of a time rounded to milliseconds, such as {@code 1h0m2.5s} or {@code 15ms}. */
    public static String duration(Duration time) {
        long millis = Math.round(time.toNanos() / 1e6);
        if (millis < 1000) {
            return millis == 0 ? "0s" : millis + "ms";
        }
        String seconds = BigDecimal.valueOf(millis % 60_000, 3).stripTrailingZeros().toPlainString() + "s";
        long minutes = millis / 60_000;
        if (minutes == 0) {
            return seconds;
        }
        return (minutes < 60 ? "" : minutes / 60 + "h") + minutes % 60 + "m" + seconds;
    }
}
