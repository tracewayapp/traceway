package com.tracewayapp.traceway.email;

import java.nio.charset.StandardCharsets;

/** Go's {@code mime.QEncoding.Encode} and {@code mime/quotedprintable.Writer}. */
final class Mime {
    private Mime() {}

    /** A header word, Q-encoded only when it holds characters that need it. */
    static String qEncode(String s) {
        boolean plain = true;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c < ' ' || c > '~' || (c == '=' && s.startsWith("=?", i))) {
                plain = false;
                break;
            }
        }
        if (plain) {
            return s;
        }
        StringBuilder out = new StringBuilder();
        StringBuilder word = new StringBuilder();
        for (byte raw : s.getBytes(StandardCharsets.UTF_8)) {
            int c = raw & 0xff;
            String enc;
            if (c == ' ') {
                enc = "_";
            } else if (c >= '!' && c <= '~' && c != '=' && c != '?' && c != '_') {
                enc = String.valueOf((char) c);
            } else {
                enc = String.format("=%02X", c);
            }
            if (word.length() + enc.length() > 75 - "=?utf-8?q??=".length()) {
                out.append(out.isEmpty() ? "" : " ").append("=?utf-8?q?").append(word).append("?=");
                word.setLength(0);
            }
            word.append(enc);
        }
        out.append(out.isEmpty() ? "" : " ").append("=?utf-8?q?").append(word).append("?=");
        return out.toString();
    }

    /** Quoted-printable with soft breaks at 76 characters and CRLF line ends. */
    static String quotedPrintable(String text) {
        byte[] data = text.getBytes(StandardCharsets.UTF_8);
        StringBuilder out = new StringBuilder();
        StringBuilder line = new StringBuilder();
        for (int i = 0; i < data.length; i++) {
            int c = data[i] & 0xff;
            if (c == '\r' && i + 1 < data.length && data[i + 1] == '\n') {
                continue;
            }
            if (c == '\n') {
                endLine(out, line, true);
                continue;
            }
            String enc;
            boolean last = i + 1 == data.length || data[i + 1] == '\n' || (data[i + 1] == '\r' && i + 2 < data.length && data[i + 2] == '\n');
            if ((c >= '!' && c <= '~' && c != '=') || ((c == ' ' || c == '\t') && !last)) {
                enc = String.valueOf((char) c);
            } else {
                enc = String.format("=%02X", c);
            }
            if (line.length() + enc.length() > 75) {
                out.append(line).append("=\r\n");
                line.setLength(0);
            }
            line.append(enc);
        }
        out.append(line);
        return out.toString();
    }

    private static void endLine(StringBuilder out, StringBuilder line, boolean hard) {
        out.append(line).append(hard ? "\r\n" : "=\r\n");
        line.setLength(0);
    }
}
