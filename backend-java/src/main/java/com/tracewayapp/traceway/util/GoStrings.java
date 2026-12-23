package com.tracewayapp.traceway.util;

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
        int end = s.length();
        while (end > 0 && s.charAt(end - 1) == c) {
            end--;
        }
        return s.substring(0, end);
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
}
