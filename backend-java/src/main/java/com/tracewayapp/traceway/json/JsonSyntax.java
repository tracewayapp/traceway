package com.tracewayapp.traceway.json;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;

/**
 * Reads JSON text the way Go's {@code encoding/json} scanner does, for the two things Jackson does differently: the message
 * about a body that is not JSON, which handlers echo to the client, and text that is not Unicode, which Go replaces.
 */
public final class JsonSyntax {
    private static final int MAX_DEPTH = 10_000;
    private static final byte[] REPLACEMENT = "\uFFFD".getBytes(StandardCharsets.UTF_8);

    private static final class SyntaxException extends Exception {
        SyntaxException(String message) {
            super(message, null, false, false);
        }
    }

    /** The text ended inside a value. */
    private static final class EndException extends Exception {
        EndException() {
            super(null, null, false, false);
        }
    }

    private final byte[] text;
    private int next;

    private JsonSyntax(byte[] text) {
        this.text = text;
    }

    /** What {@code json.Decoder} says about the first value of a body, or empty when it reads. */
    public static Optional<String> streamError(byte[] text) {
        JsonSyntax scan = new JsonSyntax(text);
        try {
            scan.skipSpace();
            if (scan.next == text.length) {
                return Optional.of("EOF");
            }
            scan.value();
            return Optional.empty();
        } catch (EndException e) {
            return Optional.of("unexpected EOF");
        } catch (SyntaxException e) {
            return Optional.of(e.getMessage());
        }
    }

    /** Whether the start of a body is enough for {@code json.Decoder}: it holds a whole value, or a mistake. */
    public static boolean isDecided(byte[] start) {
        return !streamError(start).orElse("").endsWith("EOF");
    }

    /** What {@code json.Unmarshal} says about a document, or empty when it reads. */
    public static Optional<String> documentError(byte[] text) {
        JsonSyntax scan = new JsonSyntax(text);
        try {
            scan.value();
            scan.skipSpace();
            if (scan.next < text.length) {
                scan.next++;
                throw scan.unexpected("after top-level value");
            }
            return Optional.empty();
        } catch (EndException e) {
            return Optional.of("unexpected end of JSON input");
        } catch (SyntaxException e) {
            return Optional.of(e.getMessage());
        }
    }

    /** One member of an object, its value as written. */
    public record Member(String name, byte[] value) {}

    /** The members of an object in order. The text must be one that {@link #documentError} accepts. */
    public static List<Member> members(byte[] object) {
        List<Member> members = new ArrayList<>();
        JsonSyntax scan = new JsonSyntax(object);
        scan.split('}', () -> {
            byte[] name = scan.cut();
            scan.token();
            members.add(new Member(GoJson.decode(replaceUnreadable(name), String.class), scan.cut()));
        });
        return members;
    }

    /** The elements of an array, as {@link #members} reads those of an object. */
    public static List<byte[]> elements(byte[] array) {
        List<byte[]> elements = new ArrayList<>();
        JsonSyntax scan = new JsonSyntax(array);
        scan.split(']', () -> elements.add(scan.cut()));
        return elements;
    }

    private interface Step {
        void run() throws SyntaxException, EndException, IOException;
    }

    private void split(char close, Step item) {
        try {
            token();
            if (token() == close) {
                return;
            }
            next--;
            do {
                item.run();
            } while (token() == ',');
        } catch (SyntaxException | EndException | IOException e) {
            throw new IllegalArgumentException("not a valid document", e);
        }
    }

    private byte[] cut() throws SyntaxException, EndException {
        skipSpace();
        int start = next;
        value();
        return Arrays.copyOfRange(text, start, next);
    }

    /**
     * The document with everything Go reads as U+FFFD written as that: bytes that are not UTF-8, and escapes of half a
     * surrogate pair. The same array when there is none.
     */
    public static byte[] replaceUnreadable(byte[] text) {
        ByteArrayOutputStream out = null;
        int copied = 0;
        for (int i = 0; i < text.length; ) {
            int skipped = 0;
            int length = utf8Length(text, i);
            if (length == 0) {
                skipped = 1;
            } else if (text[i] == '\\') {
                int unit = codeUnit(text, i);
                if (!Character.isSurrogate((char) Math.max(0, unit))) {
                    length = 2;
                } else if (Character.isHighSurrogate((char) unit) && Character.isLowSurrogate((char) Math.max(0, codeUnit(text, i + 6)))) {
                    length = 12;
                } else {
                    skipped = 6;
                }
            }
            if (skipped > 0) {
                out = out == null ? new ByteArrayOutputStream(text.length + 16) : out;
                out.write(text, copied, i - copied);
                out.writeBytes(REPLACEMENT);
                copied = i + skipped;
            }
            i += skipped > 0 ? skipped : length;
        }
        if (out == null) {
            return text;
        }
        out.write(text, copied, text.length - copied);
        return out.toByteArray();
    }

    /** The value of the unicode escape at {@code at}, -1 when there is none. */
    private static int codeUnit(byte[] text, int at) {
        if (at + 6 > text.length || text[at] != '\\' || text[at + 1] != 'u') {
            return -1;
        }
        int unit = 0;
        for (int i = at + 2; i < at + 6; i++) {
            int digit = Character.digit(text[i], 16);
            if (digit < 0) {
                return -1;
            }
            unit = unit << 4 | digit;
        }
        return unit;
    }

    /** The bytes of the UTF-8 character at {@code at}, 0 when there is none. */
    public static int utf8Length(byte[] text, int at) {
        int lead = text[at] & 0xff;
        int length = lead < 0x80 ? 1 : lead < 0xc2 ? 0 : lead < 0xe0 ? 2 : lead < 0xf0 ? 3 : lead < 0xf5 ? 4 : 0;
        if (length < 2) {
            return length;
        }
        if (at + length > text.length) {
            return 0;
        }
        int second = text[at + 1] & 0xff;
        int least = lead == 0xe0 ? 0xa0 : lead == 0xf0 ? 0x90 : 0x80;
        int most = lead == 0xed ? 0x9f : lead == 0xf4 ? 0x8f : 0xbf;
        if (second < least || second > most) {
            return 0;
        }
        for (int i = 2; i < length; i++) {
            if ((text[at + i] & 0xc0) != 0x80) {
                return 0;
            }
        }
        return length;
    }

    /** Reads one value. The open containers are kept in {@code open}, so nesting cannot exhaust the thread's stack. */
    private void value() throws SyntaxException, EndException {
        byte[] open = new byte[64];
        int depth = 0;
        while (true) {
            byte c = token();
            if (c == '{' || c == '[') {
                if (depth == MAX_DEPTH) {
                    throw unexpected("exceeded max depth");
                }
                if (depth == open.length) {
                    open = Arrays.copyOf(open, depth * 2);
                }
                open[depth++] = c;
                c = token();
                if (c == '}' && open[depth - 1] == '{' || c == ']' && open[depth - 1] == '[') {
                    depth--;
                } else {
                    if (open[depth - 1] == '{') {
                        key(c);
                    } else {
                        next--;
                    }
                    continue;
                }
            } else {
                scalar(c);
            }
            while (true) {
                if (depth == 0) {
                    return;
                }
                boolean object = open[depth - 1] == '{';
                c = token();
                if (c == ',') {
                    if (object) {
                        key(token());
                    }
                    break;
                }
                if (c != (object ? '}' : ']')) {
                    throw unexpected(object ? "after object key:value pair" : "after array element");
                }
                depth--;
            }
        }
    }

    private void key(byte c) throws SyntaxException, EndException {
        if (c != '"') {
            throw unexpected("looking for beginning of object key string");
        }
        string();
        if (token() != ':') {
            throw unexpected("after object key");
        }
    }

    private void scalar(byte c) throws SyntaxException, EndException {
        switch (c) {
            case '"' -> string();
            case 't' -> literal("true");
            case 'f' -> literal("false");
            case 'n' -> literal("null");
            default -> {
                if (c != '-' && !isDigit(c)) {
                    throw unexpected("looking for beginning of value");
                }
                number(c);
            }
        }
    }

    private void string() throws SyntaxException, EndException {
        while (true) {
            byte c = read();
            if (c == '"') {
                return;
            }
            if (c == '\\') {
                escape(next - 1);
            } else if (c >= 0 && c < 0x20) {
                throw unexpected("in string");
            }
        }
    }

    private void escape(int start) throws SyntaxException, EndException {
        switch (read()) {
            case '"', '\\', '/', 'b', 'f', 'n', 'r', 't' -> { }
            case 'u' -> {
                for (int i = 0; i < 4; i++) {
                    if (Character.digit(read(), 16) < 0) {
                        throw badEscape(start, 6);
                    }
                }
            }
            default -> throw badEscape(start, 2);
        }
    }

    private SyntaxException badEscape(int start, int length) {
        int end = Math.min(text.length, start + length);
        return new SyntaxException("invalid escape sequence " + quoteSequence(start, end) + " in string");
    }

    private void number(byte first) throws SyntaxException, EndException {
        if (first == '-') {
            if (peek() == '0') {
                next++;
            } else {
                digits();
            }
        } else if (first != '0') {
            skipDigits();
        }
        if (peek() == '.') {
            next++;
            digits();
        }
        if (peek() == 'e' || peek() == 'E') {
            next++;
            if (peek() == '+' || peek() == '-') {
                next++;
            }
            digits();
        }
    }

    private void digits() throws SyntaxException, EndException {
        if (!isDigit(read())) {
            throw unexpected("in numeric literal");
        }
        skipDigits();
    }

    private void skipDigits() {
        while (isDigit(peek())) {
            next++;
        }
    }

    private void literal(String word) throws SyntaxException, EndException {
        for (int i = 1; i < word.length(); i++) {
            if (read() != word.charAt(i)) {
                throw unexpected("in literal " + word + " (expecting '" + word.charAt(i) + "')");
            }
        }
    }

    private static boolean isDigit(int c) {
        return c >= '0' && c <= '9';
    }

    private byte token() throws EndException {
        skipSpace();
        return read();
    }

    private void skipSpace() {
        while (next < text.length && (text[next] == ' ' || text[next] == '\t' || text[next] == '\n' || text[next] == '\r')) {
            next++;
        }
    }

    private byte read() throws EndException {
        if (next == text.length) {
            throw new EndException();
        }
        return text[next++];
    }

    /** 0 at the end. */
    private byte peek() {
        return next < text.length ? text[next] : 0;
    }

    /** Names the character that was read last. */
    private SyntaxException unexpected(String context) {
        int at = next - 1;
        int length = utf8Length(text, at);
        String shown = switch (text[at]) {
            case '\'' -> "\\'";
            case '"' -> "\"";
            default -> length == 0 ? "\\x%02x".formatted(text[at] & 0xff) : escaped(new String(text, at, length, StandardCharsets.UTF_8));
        };
        return new SyntaxException("invalid character '" + shown + "' " + context);
    }

    /** The way encoding/json shows a sequence: in back quotes when every character can be seen, else like strconv.Quote. */
    private String quoteSequence(int start, int end) {
        StringBuilder quoted = new StringBuilder();
        boolean raw = true;
        for (int i = start; i < end; ) {
            int length = utf8Length(text, i);
            if (length == 0) {
                raw = false;
                quoted.append("\\x%02x".formatted(text[i++] & 0xff));
                continue;
            }
            String character = new String(text, i, length, StandardCharsets.UTF_8);
            int code = character.codePointAt(0);
            raw &= code != '`' && code != 0xfffd && code != 0xad && !Character.isISOControl(code)
                    && !Character.isWhitespace(code) && !Character.isSpaceChar(code);
            quoted.append(character.equals("\"") ? "\\\"" : escaped(character));
            i += length;
        }
        return raw ? "`" + new String(text, start, end - start, StandardCharsets.UTF_8) + "`" : "\"" + quoted + "\"";
    }

    private static String escaped(String character) {
        int code = character.codePointAt(0);
        return switch (code) {
            case '\\' -> "\\\\";
            case 0x07 -> "\\a";
            case '\b' -> "\\b";
            case '\f' -> "\\f";
            case '\n' -> "\\n";
            case '\r' -> "\\r";
            case '\t' -> "\\t";
            case 0x0b -> "\\v";
            default -> code < 0x20 || code == 0x7f ? "\\x%02x".formatted(code)
                    : Character.isISOControl(code) || code == 0xa0 || code == 0xad ? "\\u%04x".formatted(code) : character;
        };
    }
}
