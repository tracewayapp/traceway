package com.tracewayapp.traceway.queries.logquery;

import com.tracewayapp.traceway.queries.text.GoStrings;
import java.io.ByteArrayOutputStream;

/** The escapers of Go's {@code text/template}, {@code net/url} and {@code encoding/base64} that templates can call. */
final class Escapes {
    private Escapes() {}

    static String html(String s) {
        StringBuilder out = new StringBuilder(s.length());
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case 0 -> out.append('\ufffd');
                case '"' -> out.append("&#34;");
                case '\'' -> out.append("&#39;");
                case '&' -> out.append("&amp;");
                case '<' -> out.append("&lt;");
                case '>' -> out.append("&gt;");
                default -> out.append(c);
            }
        }
        return out.toString();
    }

    static String js(String s) {
        StringBuilder out = new StringBuilder(s.length());
        s.codePoints().forEach(c -> {
            if (c == '\\' || c == '\'' || c == '"') {
                out.append('\\').append((char) c);
            } else if (c < ' ' || c == '<' || c == '>' || c == '&' || c == '=' || c >= 0x80 && !isPrint(c)) {
                out.append(String.format("\\u%04X", c));
            } else {
                out.appendCodePoint(c);
            }
        });
        return out.toString();
    }

    private static boolean isPrint(int c) {
        return Character.getType(c) == Character.SURROGATE || GoStrings.isPrint(c);
    }

    /** {@code url.QueryEscape}. */
    static String query(String s) {
        StringBuilder out = new StringBuilder(s.length());
        for (byte b : GoStrings.toBytes(s)) {
            char c = (char) (b & 0xff);
            if (c < 0x80 && Character.isLetterOrDigit(c) || "-_.~".indexOf(c) >= 0) {
                out.append(c);
            } else if (c == ' ') {
                out.append('+');
            } else {
                out.append(String.format("%%%02X", (int) c));
            }
        }
        return out.toString();
    }

    /** The decoded text, or the text of the error. Line breaks are skipped. */
    static String decodeBase64(String s) {
        byte[] in = GoStrings.toBytes(s);
        ByteArrayOutputStream out = new ByteArrayOutputStream(in.length);
        int bits = 0;
        int held = 0;
        for (int i = 0; i < in.length; i++) {
            char c = (char) (in[i] & 0xff);
            if (c == '\n' || c == '\r') {
                continue;
            }
            int value = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/".indexOf(c);
            if (value < 0) {
                int wrong = c == '=' ? wrongPadding(in, i, held) : i;
                if (wrong >= 0) {
                    return corrupt(wrong);
                }
                out.write(bits >> (held == 2 ? 4 : 10));
                if (held == 3) {
                    out.write(bits >> 2);
                }
                return GoStrings.fromBytes(out.toByteArray());
            }
            bits = bits << 6 | value;
            if (++held == 4) {
                out.write(bits >> 16);
                out.write(bits >> 8);
                out.write(bits);
                bits = 0;
                held = 0;
            }
        }
        return held == 0 ? GoStrings.fromBytes(out.toByteArray()) : corrupt(in.length - held);
    }

    /** Where the padding that starts at {@code at} is wrong, -1 when it ends the text as it should. */
    private static int wrongPadding(byte[] in, int at, int held) {
        if (held < 2) {
            return at;
        }
        int next = skipLineBreaks(in, at + 1);
        if (held == 2) {
            if (next == in.length) {
                return next;
            }
            if (in[next] != '=') {
                return next - 1;
            }
            next = skipLineBreaks(in, next + 1);
        }
        return next < in.length ? next : -1;
    }

    private static int skipLineBreaks(byte[] in, int i) {
        while (i < in.length && (in[i] == '\n' || in[i] == '\r')) {
            i++;
        }
        return i;
    }

    private static String corrupt(int position) {
        return "illegal base64 data at input byte " + position;
    }
}
