package com.tracewayapp.traceway.services.email;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Text outside ASCII in mail: encoded words in headers (RFC 2047) and quoted-printable bodies (RFC 2045). */
final class Mime {
    private Mime() {}

    private static final int MAX_CONTENT = 75 - "=?UTF-8?q?".length() - "?=".length();
    private static final int MAX_BASE64 = MAX_CONTENT / 4 * 3;

    private static boolean plain(String s) {
        return s.chars().allMatch(c -> (c >= ' ' && c <= '~') || c == '\t');
    }

    /** A header word, Q-encoded only when it holds characters that need it. */
    static String qEncode(String s) {
        if (plain(s)) {
            return s;
        }
        StringBuilder out = new StringBuilder("=?utf-8?q?");
        int length = 0;
        for (int i = 0; i < s.length(); ) {
            int cp = s.codePointAt(i);
            i += Character.charCount(cp);
            StringBuilder enc = new StringBuilder();
            boolean literal = cp >= ' ' && cp <= '~' && cp != '=' && cp != '?' && cp != '_';
            if (literal) {
                enc.append(cp == ' ' ? '_' : (char) cp);
            } else {
                for (byte b : Character.toString(cp).getBytes(StandardCharsets.UTF_8)) {
                    enc.append(String.format("=%02X", b & 0xff));
                }
            }
            if (length + enc.length() > MAX_CONTENT) {
                out.append("?= =?utf-8?q?");
                length = 0;
            }
            out.append(enc);
            length += enc.length();
        }
        return out.append("?=").toString();
    }

    /** A header word, Base64-encoded only when it holds characters that need it. */
    static String bEncode(String s) {
        if (plain(s)) {
            return s;
        }
        StringBuilder out = new StringBuilder("=?utf-8?b?");
        ByteArrayOutputStream word = new ByteArrayOutputStream();
        for (int i = 0; i < s.length(); ) {
            int cp = s.codePointAt(i);
            i += Character.charCount(cp);
            byte[] b = Character.toString(cp).getBytes(StandardCharsets.UTF_8);
            if (word.size() + b.length > MAX_BASE64) {
                out.append(Base64.getEncoder().encodeToString(word.toByteArray())).append("?= =?utf-8?b?");
                word.reset();
            }
            word.writeBytes(b);
        }
        return out.append(Base64.getEncoder().encodeToString(word.toByteArray())).append("?=").toString();
    }

    private static final Pattern WORD = Pattern.compile("=\\?([^?]+)\\?([bBqQ])\\?([^?]*)\\?=");

    /** Thrown for a well-formed encoded word whose charset Go does not know. */
    static final class CharsetException extends Exception {}

    /** {@code (*mime.WordDecoder).Decode}: the decoded word, or null when {@code s} is not an encoded word. */
    static String decodeWord(String s) throws CharsetException {
        Matcher m = WORD.matcher(s);
        if (!m.matches()) {
            return null;
        }
        byte[] content;
        if (m.group(2).equalsIgnoreCase("b")) {
            try {
                content = Base64.getDecoder().decode(m.group(3));
            } catch (IllegalArgumentException e) {
                return null;
            }
        } else {
            content = qDecode(m.group(3));
            if (content == null) {
                return null;
            }
        }
        return switch (m.group(1).toLowerCase(Locale.ROOT)) {
            case "utf-8" -> new String(content, StandardCharsets.UTF_8);
            case "iso-8859-1" -> new String(content, StandardCharsets.ISO_8859_1);
            case "us-ascii" -> new String(content, StandardCharsets.US_ASCII);
            default -> throw new CharsetException();
        };
    }

    private static byte[] qDecode(String s) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '_') {
                out.write(' ');
            } else if (c == '=') {
                if (i + 2 >= s.length()) {
                    return null;
                }
                int hi = Character.digit(s.charAt(i + 1), 16);
                int lo = Character.digit(s.charAt(i + 2), 16);
                if (hi < 0 || lo < 0) {
                    return null;
                }
                out.write(hi << 4 | lo);
                i += 2;
            } else if ((c >= ' ' && c <= '~') || c == '\n' || c == '\r' || c == '\t') {
                out.write(c);
            } else {
                return null;
            }
        }
        return out.toByteArray();
    }

    /** Quoted-printable with soft breaks at 76 characters and CRLF line ends. */
    static String quotedPrintable(String text) {
        byte[] data = text.getBytes(StandardCharsets.UTF_8);
        StringBuilder out = new StringBuilder(data.length + data.length / 8);
        StringBuilder line = new StringBuilder(80);
        boolean cr = false;
        for (byte raw : data) {
            int c = raw & 0xff;
            if (c == '\n' || c == '\r') {
                if (cr && c == '\n') {
                    cr = false;
                    continue;
                }
                if (c == '\r') {
                    cr = true;
                }
                lastByte(out, line);
                out.append(line).append("\r\n");
                line.setLength(0);
                continue;
            }
            if ((c >= '!' && c <= '~' && c != '=') || c == ' ' || c == '\t') {
                if (line.length() == 75) {
                    softBreak(out, line);
                }
                line.append((char) c);
                cr = false;
            } else {
                encode(out, line, c);
            }
        }
        lastByte(out, line);
        return out.append(line).toString();
    }

    private static void encode(StringBuilder out, StringBuilder line, int c) {
        if (75 - line.length() < 3) {
            softBreak(out, line);
        }
        line.append(String.format("=%02X", c));
    }

    private static void softBreak(StringBuilder out, StringBuilder line) {
        out.append(line).append("=\r\n");
        line.setLength(0);
    }

    /** A space or tab may not end a line. */
    private static void lastByte(StringBuilder out, StringBuilder line) {
        if (line.isEmpty()) {
            return;
        }
        char c = line.charAt(line.length() - 1);
        if (c == ' ' || c == '\t') {
            line.setLength(line.length() - 1);
            encode(out, line, c);
        }
    }
}
