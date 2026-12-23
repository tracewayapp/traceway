package com.tracewayapp.traceway.util;

import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;

/** Go's {@code strconv.Quote}, the {@code %q} verb. */
public final class GoQuote {
    private GoQuote() {}

    private static final String HEX = "0123456789abcdef";

    public static String quote(String s) {
        StringBuilder b = new StringBuilder(s.length() + 2).append('"');
        s.codePoints().forEach(r -> append(b, r));
        return b.append('"').toString();
    }

    /** Bytes that are not UTF-8 are shown as {@code \\xNN}, as Go shows them. */
    public static String quote(byte[] bytes) {
        StringBuilder b = new StringBuilder(bytes.length + 2).append('"');
        for (int i = 0; i < bytes.length; ) {
            int length = runeLength(bytes, i);
            if (length == 0) {
                hex(b.append("\\x"), bytes[i++] & 0xff, 2);
                continue;
            }
            append(b, new String(bytes, i, length, StandardCharsets.UTF_8).codePointAt(0));
            i += length;
        }
        return b.append('"').toString();
    }

    /** How many bytes the character at {@code i} takes, or 0 when they are not UTF-8. */
    private static int runeLength(byte[] bytes, int i) {
        for (int length = 1; length <= 4 && i + length <= bytes.length; length++) {
            try {
                StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes, i, length));
                return length;
            } catch (CharacterCodingException e) {
                // Not a whole character yet, or never one.
            }
        }
        return 0;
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
