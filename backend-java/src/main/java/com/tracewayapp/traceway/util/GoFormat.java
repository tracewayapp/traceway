package com.tracewayapp.traceway.util;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.charset.StandardCharsets;

/** The {@code fmt} verbs whose Java counterparts print something else. */
public final class GoFormat {
    private GoFormat() {}

    /** {@code %.<digits>f}: the exact binary value rounded half to even. */
    public static String fixed(double v, int digits) {
        if (Double.isNaN(v)) {
            return "NaN";
        }
        if (Double.isInfinite(v)) {
            return v > 0 ? "+Inf" : "-Inf";
        }
        String s = new BigDecimal(Math.abs(v)).setScale(digits, RoundingMode.HALF_EVEN).toPlainString();
        return Double.doubleToRawLongBits(v) < 0 ? "-" + s : s;
    }

    /** {@code %q} of a string ({@code strconv.Quote}). */
    public static String quote(String s) {
        StringBuilder b = new StringBuilder(s.length() + 2).append('"');
        s.codePoints().forEach(c -> {
            switch (c) {
                case '"' -> b.append("\\\"");
                case '\\' -> b.append("\\\\");
                case 7 -> b.append("\\a");
                case '\b' -> b.append("\\b");
                case '\f' -> b.append("\\f");
                case '\n' -> b.append("\\n");
                case '\r' -> b.append("\\r");
                case '\t' -> b.append("\\t");
                case 11 -> b.append("\\v");
                default -> {
                    if (printable(c)) {
                        b.appendCodePoint(c);
                    } else if (c < ' ' || c == 0x7f) {
                        b.append(String.format("\\x%02x", c));
                    } else if (c >= 0xd800 && c < 0xe000) {
                        b.append("\\ufffd");
                    } else if (c < 0x10000) {
                        b.append(String.format("\\u%04x", c));
                    } else {
                        b.append(String.format("\\U%08x", c));
                    }
                }
            }
        });
        return b.append('"').toString();
    }

    private static boolean printable(int c) {
        if (c == ' ') {
            return true;
        }
        return switch (Character.getType(c)) {
            case Character.CONTROL, Character.FORMAT, Character.SURROGATE, Character.PRIVATE_USE, Character.UNASSIGNED,
                    Character.SPACE_SEPARATOR, Character.LINE_SEPARATOR, Character.PARAGRAPH_SEPARATOR -> false;
            default -> true;
        };
    }

    /** {@code len(s)}: the length in UTF-8 bytes. */
    public static int byteLength(String s) {
        return s.getBytes(StandardCharsets.UTF_8).length;
    }

    /** {@code utf8.RuneCountInString}. */
    public static int runeCount(String s) {
        return s.codePointCount(0, s.length());
    }

    /** At most {@code n} runes of {@code s}. */
    public static String truncateRunes(String s, int n) {
        if (n <= 0) {
            return "";
        }
        return runeCount(s) <= n ? s : s.substring(0, s.offsetByCodePoints(0, n));
    }
}
