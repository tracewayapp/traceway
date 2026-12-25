package com.tracewayapp.traceway.util;

import java.math.BigDecimal;
import java.math.RoundingMode;

/** The {@code fmt} verbs whose Java counterparts print something else. */
public final class TextFormat {
    private TextFormat() {}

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

    /** {@code strconv.Atoi}, or null when it fails. One past 32 bits becomes the nearest there is, which no id has. */
    public static Integer atoi(String s) {
        try {
            return Math.clamp(IntegerText.parse(s, 10), Integer.MIN_VALUE, Integer.MAX_VALUE);
        } catch (IntegerText.NumberException e) {
            return null;
        }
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
