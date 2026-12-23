package com.tracewayapp.traceway.queries.text;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;

/**
 * Go's string rules: byte order, {@code strconv.Quote} and {@code strconv.Unquote}. A Go string may hold bytes that are
 * not UTF-8; here such a byte is an unpaired low surrogate, U+DC00 plus the byte, so that names can still be refused
 * and literals printed as they were written.
 */
public final class GoStrings {
    private GoStrings() {}

    /** Go compares strings by their UTF-8 bytes, which is code point order; Java's compareTo is UTF-16 order. */
    public static int compare(String a, String b) {
        int n = Math.min(a.length(), b.length());
        for (int i = 0; i < n; i++) {
            char x = a.charAt(i);
            char y = b.charAt(i);
            if (x != y) {
                boolean xs = Character.isSurrogate(x);
                boolean ys = Character.isSurrogate(y);
                if (xs != ys) {
                    return xs ? 1 : -1;
                }
                return x < y ? -1 : 1;
            }
        }
        return Integer.compare(a.length(), b.length());
    }

    /** {@code len(s)}: the length in UTF-8 bytes. */
    public static int utf8Length(String s) {
        int n = 0;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c < 0x80) {
                n++;
            } else if (c < 0x800) {
                n += 2;
            } else if (Character.isHighSurrogate(c) && i + 1 < s.length() && Character.isLowSurrogate(s.charAt(i + 1))) {
                n += 4;
                i++;
            } else if (isRawByte(c)) {
                n++;
            } else {
                n += 3;
            }
        }
        return n;
    }

    /** {@code strconv.ParseInt(s, 10, 64)}, null when it returns an error. */
    public static Long tryParseLong(String s) {
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if ((c < '0' || c > '9') && (i > 0 || c != '+' && c != '-')) {
                return null;
            }
        }
        try {
            return Long.parseLong(s);
        } catch (NumberFormatException e) {
            return null;
        }
    }

    /** {@code strings.ContainsAny}, for characters of the basic plane. */
    public static boolean containsAny(String s, String characters) {
        for (int i = 0; i < characters.length(); i++) {
            if (s.indexOf(characters.charAt(i)) >= 0) {
                return true;
            }
        }
        return false;
    }

    /** {@code utf8.ValidString}. */
    public static boolean isValidUtf8(String s) {
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (Character.isHighSurrogate(c)) {
                i++;
            } else if (isRawByte(c)) {
                return false;
            }
        }
        return true;
    }

    private static boolean isRawByte(int c) {
        return c >= 0xdc80 && c <= 0xdcff;
    }

    /** {@code strconv.Quote}, fmt's {@code %q}. */
    public static String quote(String s) {
        StringBuilder out = new StringBuilder(s.length() + 2).append('"');
        s.codePoints().forEach(c -> appendQuoted(out, c, '"'));
        return out.append('"').toString();
    }

    /** {@code strconv.QuoteRune}, fmt's {@code %q} of a rune. */
    public static String quoteRune(int c) {
        StringBuilder out = new StringBuilder().append('\'');
        appendQuoted(out, Character.isValidCodePoint(c) ? c : 0xfffd, '\'');
        return out.append('\'').toString();
    }

    private static void appendQuoted(StringBuilder out, int c, char quote) {
        if (c == quote || c == '\\') {
            out.append('\\').append((char) c);
            return;
        }
        if (isPrint(c)) {
            out.appendCodePoint(c);
            return;
        }
        switch (c) {
            case 0x07 -> out.append("\\a");
            case '\b' -> out.append("\\b");
            case '\f' -> out.append("\\f");
            case '\n' -> out.append("\\n");
            case '\r' -> out.append("\\r");
            case '\t' -> out.append("\\t");
            case 0x0b -> out.append("\\v");
            default -> {
                if (isRawByte(c)) {
                    out.append(String.format("\\x%02x", c - 0xdc00));
                } else if (c < ' ' || c == 0x7f) {
                    out.append(String.format("\\x%02x", c));
                } else if (Character.isBmpCodePoint(c)) {
                    out.append(String.format("\\u%04x", Character.isSurrogate((char) c) ? 0xfffd : c));
                } else {
                    out.append(String.format("\\U%08x", c));
                }
            }
        }
    }

    /** {@code strconv.IsPrint}: letters, marks, numbers, punctuation, symbols and the ASCII space. */
    public static boolean isPrint(int c) {
        if (c < 0x80) {
            return c >= ' ' && c < 0x7f;
        }
        return switch (Character.getType(c)) {
            case Character.CONTROL, Character.FORMAT, Character.SURROGATE, Character.PRIVATE_USE, Character.UNASSIGNED,
                 Character.SPACE_SEPARATOR, Character.LINE_SEPARATOR, Character.PARAGRAPH_SEPARATOR -> false;
            default -> true;
        };
    }

    /**
     * {@code strconv.Unquote} for a double, single or back quoted string, except that single quotes may hold more than
     * one character ({@code strutil.Unquote} of Prometheus). Returns null when the text is not a valid literal.
     */
    public static String unquote(String s) {
        int n = s.length();
        if (n < 2) {
            return null;
        }
        char quote = s.charAt(0);
        if (quote != s.charAt(n - 1) || quote != '"' && quote != '\'' && quote != '`') {
            return null;
        }
        String body = s.substring(1, n - 1);
        if (quote == '`') {
            return body.indexOf('`') >= 0 ? null : body;
        }
        if (body.indexOf('\n') >= 0) {
            return null;
        }
        if (body.indexOf('\\') < 0) {
            return body.indexOf(quote) >= 0 ? null : body;
        }
        ByteArrayOutputStream out = new ByteArrayOutputStream(body.length());
        int i = 0;
        while (i < body.length()) {
            int c = body.codePointAt(i);
            if (c == quote) {
                return null;
            }
            i += Character.charCount(c);
            if (c != '\\') {
                writeRune(out, c);
                continue;
            }
            if (i >= body.length()) {
                return null;
            }
            char e = body.charAt(i++);
            switch (e) {
                case 'a' -> out.write(7);
                case 'b' -> out.write('\b');
                case 'f' -> out.write('\f');
                case 'n' -> out.write('\n');
                case 'r' -> out.write('\r');
                case 't' -> out.write('\t');
                case 'v' -> out.write(0x0b);
                case '\\' -> out.write('\\');
                case '\'', '"' -> {
                    if (e != quote) {
                        return null;
                    }
                    out.write(e);
                }
                case 'x', 'u', 'U' -> {
                    int width = e == 'x' ? 2 : e == 'u' ? 4 : 8;
                    long value = digits(body, i, width, 16);
                    if (value < 0 || e != 'x' && (value > Character.MAX_CODE_POINT || value >= 0xd800 && value < 0xe000)) {
                        return null;
                    }
                    i += width;
                    if (e == 'x') {
                        out.write((int) value);
                    } else {
                        writeRune(out, (int) value);
                    }
                }
                case '0', '1', '2', '3', '4', '5', '6', '7' -> {
                    long value = digits(body, i - 1, 3, 8);
                    if (value < 0 || value > 255) {
                        return null;
                    }
                    i += 2;
                    out.write((int) value);
                }
                default -> {
                    return null;
                }
            }
        }
        return decode(out.toByteArray());
    }

    /** The bytes of a Go string, raw ones as they were. */
    public static byte[] toBytes(String s) {
        if (isValidUtf8(s)) {
            return s.getBytes(StandardCharsets.UTF_8);
        }
        ByteArrayOutputStream out = new ByteArrayOutputStream(s.length());
        s.codePoints().forEach(c -> writeRune(out, c));
        return out.toByteArray();
    }

    /** The Go string of these bytes; those that are not UTF-8 stay raw. */
    public static String fromBytes(byte[] bytes) {
        return fromBytes(bytes, 0, bytes.length);
    }

    public static String fromBytes(byte[] bytes, int from, int to) {
        String text = new String(bytes, from, to - from, StandardCharsets.UTF_8);
        return text.indexOf('\ufffd') < 0 ? text : decode(Arrays.copyOfRange(bytes, from, to));
    }

    /** The text as Go writes it to JSON: a byte that is not UTF-8 becomes U+FFFD. */
    public static String toValidUtf8(String s) {
        if (isValidUtf8(s)) {
            return s;
        }
        StringBuilder out = new StringBuilder(s.length());
        fromBytes(toBytes(s)).codePoints().forEach(c -> out.appendCodePoint(isRawByte(c) ? 0xfffd : c));
        return out.toString();
    }

    private static String decode(byte[] bytes) {
        StringBuilder out = new StringBuilder(bytes.length);
        int i = 0;
        while (i < bytes.length) {
            int b = bytes[i] & 0xff;
            int length = b < 0x80 ? 1 : b < 0xe0 ? 2 : b < 0xf0 ? 3 : 4;
            String rune = i + length > bytes.length ? "\ufffd" : new String(bytes, i, length, StandardCharsets.UTF_8);
            if (rune.codePointCount(0, rune.length()) == 1 && utf8Length(rune) == length
                && (rune.charAt(0) != 0xfffd || b == 0xef)) {
                out.append(rune);
                i += length;
            } else {
                out.append((char) (0xdc00 + b));
                i++;
            }
        }
        return out.toString();
    }

    private static long digits(String s, int start, int width, int radix) {
        if (start + width > s.length()) {
            return -1;
        }
        long value = 0;
        for (int i = start; i < start + width; i++) {
            char c = s.charAt(i);
            int d = c < 0x80 ? Character.digit(c, radix) : -1;
            if (d < 0) {
                return -1;
            }
            value = value * radix + d;
        }
        return value;
    }

    private static void writeRune(ByteArrayOutputStream out, int c) {
        if (isRawByte(c)) {
            out.write(c - 0xdc00);
            return;
        }
        out.writeBytes(Character.toString(c).getBytes(StandardCharsets.UTF_8));
    }
}
