package com.tracewayapp.traceway.util;

/** Go's {@code strconv.Quote}, the {@code %q} verb. */
public final class GoQuote {
    private GoQuote() {}

    private static final String HEX = "0123456789abcdef";

    public static String quote(String s) {
        StringBuilder b = new StringBuilder(s.length() + 2).append('"');
        s.codePoints().forEach(r -> append(b, r));
        return b.append('"').toString();
    }

    private static void append(StringBuilder b, int r) {
        if (r == '"' || r == '\\') {
            b.append('\\').append((char) r);
            return;
        }
        if (printable(r)) {
            b.appendCodePoint(r);
            return;
        }
        switch (r) {
            case 7 -> b.append("\\a");
            case '\b' -> b.append("\\b");
            case '\f' -> b.append("\\f");
            case '\n' -> b.append("\\n");
            case '\r' -> b.append("\\r");
            case '\t' -> b.append("\\t");
            case 11 -> b.append("\\v");
            default -> {
                if (r < ' ' || r == 0x7f) {
                    hex(b.append("\\x"), r, 2);
                } else if (r >= 0xD800 && r <= 0xDFFF) {
                    b.append("\\ufffd");
                } else if (r < 0x10000) {
                    hex(b.append("\\u"), r, 4);
                } else {
                    hex(b.append("\\U"), r, 8);
                }
            }
        }
    }

    private static void hex(StringBuilder b, int r, int digits) {
        for (int shift = (digits - 1) * 4; shift >= 0; shift -= 4) {
            b.append(HEX.charAt(r >> shift & 0xF));
        }
    }

    /** {@code strconv.IsPrint}: letters, marks, numbers, punctuation, symbols and the ASCII space. */
    private static boolean printable(int r) {
        if (r < 0x80) {
            return r >= ' ' && r < 0x7f;
        }
        return switch (Character.getType(r)) {
            case Character.UNASSIGNED, Character.CONTROL, Character.FORMAT, Character.PRIVATE_USE,
                 Character.SURROGATE, Character.SPACE_SEPARATOR, Character.LINE_SEPARATOR,
                 Character.PARAGRAPH_SEPARATOR -> false;
            default -> true;
        };
    }
}
