package com.tracewayapp.traceway.util;

import com.tracewayapp.traceway.json.JsonSyntax;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;

/**
 * The tokens of a JSON document as Go's {@code protojson} reads them: stricter than JSON in general about strings, and with
 * its messages and positions.
 */
final class ProtoJsonReader {
    enum Kind { END, NULL, BOOL, NUMBER, STRING, NAME, OBJECT_OPEN, OBJECT_CLOSE, ARRAY_OPEN, ARRAY_CLOSE, COMMA }

    /** @param text a string's or a name's value; null for the other kinds */
    record Token(Kind kind, int start, int end, String text) {
        boolean isScalar() {
            return kind == Kind.NULL || kind == Kind.BOOL || kind == Kind.NUMBER || kind == Kind.STRING;
        }

        private boolean endsValue() {
            return isScalar() || kind == Kind.OBJECT_CLOSE || kind == Kind.ARRAY_CLOSE;
        }
    }

    static final int MAX_DEPTH = 10_000;

    private final byte[] in;
    private int next;
    private Token last;
    private Token peeked;
    private byte[] open = new byte[32];
    private int depth;

    ProtoJsonReader(byte[] in) {
        this.in = in;
    }

    Token peek() throws IOException {
        if (peeked == null) {
            peeked = read();
        }
        return peeked;
    }

    Token read() throws IOException {
        if (peeked != null) {
            Token token = peeked;
            peeked = null;
            return token;
        }
        while (true) {
            Token token = scan();
            if (token.kind() == Kind.STRING && !isValueNext()) {
                token = name(token);
            }
            if (!isInSequence(token)) {
                throw token.kind() == Kind.END ? endOfInput() : unexpected(token);
            }
            nest(token);
            last = token;
            if (token.kind() != Kind.COMMA) {
                return token;
            }
        }
    }

    private Token name(Token string) throws IOException {
        if (last == null || (last.kind() != Kind.OBJECT_OPEN && last.kind() != Kind.COMMA)) {
            throw unexpected(string);
        }
        if (next == in.length) {
            throw endOfInput();
        }
        if (in[next] != ':') {
            throw syntaxError(next, "unexpected character " + (char) (in[next] & 0xff) + ", missing \":\" after field name");
        }
        next++;
        skipSpace();
        return new Token(Kind.NAME, string.start(), string.end(), string.text());
    }

    private boolean isInSequence(Token token) {
        return switch (token.kind()) {
            case END -> depth == 0;
            case NULL, BOOL, NUMBER, OBJECT_OPEN, ARRAY_OPEN -> isValueNext();
            case STRING, NAME -> true;
            case OBJECT_CLOSE -> depth > 0 && last.kind() != Kind.NAME && last.kind() != Kind.COMMA && open[depth - 1] == '{';
            case ARRAY_CLOSE -> depth > 0 && last.kind() != Kind.COMMA && open[depth - 1] == '[';
            case COMMA -> depth > 0 && last.endsValue();
        };
    }

    private void nest(Token token) {
        switch (token.kind()) {
            case OBJECT_OPEN, ARRAY_OPEN -> {
                if (depth == open.length) {
                    open = Arrays.copyOf(open, depth * 2);
                }
                open[depth++] = in[token.start()];
            }
            case OBJECT_CLOSE, ARRAY_CLOSE -> depth--;
            default -> { }
        }
    }

    private boolean isValueNext() {
        if (depth == 0) {
            return last == null;
        }
        return open[depth - 1] == '{' ? last.kind() == Kind.NAME : last.kind() == Kind.ARRAY_OPEN || last.kind() == Kind.COMMA;
    }

    static ProtoJson.ProtoJsonException tooDeep() {
        return new ProtoJson.ProtoJsonException("proto: exceeded max recursion depth");
    }

    /** Skips the value that comes next, whatever it is. */
    void skipValue() throws IOException {
        int nested = 0;
        do {
            switch (read().kind()) {
                case OBJECT_OPEN, ARRAY_OPEN -> {
                    if (++nested > MAX_DEPTH) {
                        throw tooDeep();
                    }
                }
                case OBJECT_CLOSE, ARRAY_CLOSE -> nested--;
                default -> { }
            }
        } while (nested > 0);
    }

    private Token scan() throws IOException {
        skipSpace();
        if (next == in.length) {
            return new Token(Kind.END, next, next, null);
        }
        return switch (in[next]) {
            case '{' -> token(Kind.OBJECT_OPEN, 1);
            case '}' -> token(Kind.OBJECT_CLOSE, 1);
            case '[' -> token(Kind.ARRAY_OPEN, 1);
            case ']' -> token(Kind.ARRAY_CLOSE, 1);
            case ',' -> token(Kind.COMMA, 1);
            case '"' -> string();
            case 'n' -> word("null", Kind.NULL);
            case 't' -> word("true", Kind.BOOL);
            case 'f' -> word("false", Kind.BOOL);
            default -> {
                int length = numberLength(next);
                if (length == 0) {
                    throw invalidValue();
                }
                yield token(Kind.NUMBER, length);
            }
        };
    }

    private Token token(Kind kind, int length) {
        Token token = new Token(kind, next, next + length, null);
        next += length;
        skipSpace();
        return token;
    }

    private Token word(String word, Kind kind) throws IOException {
        int end = next + word.length();
        for (int i = 0; i < word.length(); i++) {
            if (next + i >= in.length || in[next + i] != word.charAt(i)) {
                throw invalidValue();
            }
        }
        if (end < in.length && isWordCharacter(in[end])) {
            throw invalidValue();
        }
        return token(kind, word.length());
    }

    private static boolean isWordCharacter(byte c) {
        return c == '-' || c == '+' || c == '.' || c == '_' || (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || isDigit(c);
    }

    private static boolean isDigit(byte c) {
        return c >= '0' && c <= '9';
    }

    private byte at(int index) {
        return index < in.length ? in[index] : 0;
    }

    /** 0 when there is no JSON number at {@code start}. */
    private int numberLength(int start) {
        int i = at(start) == '-' ? start + 1 : start;
        if (at(i) == '0') {
            i++;
        } else if (isDigit(at(i))) {
            i = afterDigits(i);
        } else {
            return 0;
        }
        if (at(i) == '.') {
            if (!isDigit(at(i + 1))) {
                return 0;
            }
            i = afterDigits(i + 1);
        }
        if (at(i) == 'e' || at(i) == 'E') {
            i += at(i + 1) == '+' || at(i + 1) == '-' ? 2 : 1;
            if (!isDigit(at(i))) {
                return 0;
            }
            i = afterDigits(i);
        }
        return i < in.length && isWordCharacter(in[i]) ? 0 : i - start;
    }

    private int afterDigits(int i) {
        while (isDigit(at(i))) {
            i++;
        }
        return i;
    }

    /** Whether the whole text is one JSON number. */
    static boolean isNumber(String text) {
        byte[] bytes = text.getBytes(StandardCharsets.UTF_8);
        return bytes.length > 0 && new ProtoJsonReader(bytes).numberLength(0) == bytes.length;
    }

    private Token string() throws IOException {
        int start = next;
        int i = start + 1;
        int copied = i;
        StringBuilder text = null;
        while (true) {
            if (i >= in.length) {
                throw endOfInput();
            }
            byte c = in[i];
            if (c == '"') {
                break;
            }
            if (c < 0) {
                int length = utf8Length(i);
                if (length == 0) {
                    throw syntaxError(start, "invalid UTF-8 in string");
                }
                i += length;
            } else if (c < ' ') {
                throw syntaxError(start, "invalid character " + quotedCharacter(c) + " in string");
            } else if (c != '\\') {
                i++;
            } else {
                text = text == null ? new StringBuilder() : text;
                text.append(utf8(copied, i));
                i = escape(start, i, text);
                copied = i;
            }
        }
        String value = text == null ? utf8(copied, i) : text.append(utf8(copied, i)).toString();
        next = i + 1;
        skipSpace();
        return new Token(Kind.STRING, start, i + 1, value);
    }

    private String utf8(int start, int end) {
        return new String(in, start, end - start, StandardCharsets.UTF_8);
    }

    private static String quotedCharacter(byte c) {
        return switch (c) {
            case 7 -> "'\\a'";
            case '\b' -> "'\\b'";
            case '\f' -> "'\\f'";
            case '\n' -> "'\\n'";
            case '\r' -> "'\\r'";
            case '\t' -> "'\\t'";
            case 11 -> "'\\v'";
            default -> "'\\x%02x'".formatted(c);
        };
    }

    /** Appends what the escape at {@code i} stands for and returns the position after it. */
    private int escape(int string, int i, StringBuilder text) throws IOException {
        if (i + 1 >= in.length) {
            throw endOfInput();
        }
        switch (in[i + 1]) {
            case '"', '\\', '/' -> text.append((char) in[i + 1]);
            case 'b' -> text.append('\b');
            case 'f' -> text.append('\f');
            case 'n' -> text.append('\n');
            case 'r' -> text.append('\r');
            case 't' -> text.append('\t');
            case 'u' -> {
                char unit = codeUnit(string, i);
                text.append(unit);
                if (!Character.isSurrogate(unit)) {
                    return i + 6;
                }
                if (i + 12 > in.length) {
                    throw endOfInput();
                }
                if (in[i + 6] != '\\' || in[i + 7] != 'u' || !Character.isHighSurrogate(unit)
                        || !Character.isLowSurrogate(codeUnit(string, i + 6))) {
                    throw badEscape(string, i + 6, 6);
                }
                text.append(codeUnit(string, i + 6));
                return i + 12;
            }
            default -> throw badEscape(string, i, 2);
        }
        return i + 2;
    }

    private char codeUnit(int string, int i) throws IOException {
        if (i + 6 > in.length) {
            throw endOfInput();
        }
        int unit = 0;
        for (int k = i + 2; k < i + 6; k++) {
            int digit = Character.digit(in[k], 16);
            if (digit < 0) {
                throw badEscape(string, i, 6);
            }
            unit = unit << 4 | digit;
        }
        return (char) unit;
    }

    private IOException badEscape(int string, int i, int length) {
        return syntaxError(string, "invalid escape code " + Quoting.quote(utf8(i, i + length)) + " in string");
    }

    private int utf8Length(int i) {
        return JsonSyntax.utf8Length(in, i);
    }

    private void skipSpace() {
        while (next < in.length && (in[next] == ' ' || in[next] == '\n' || in[next] == '\r' || in[next] == '\t')) {
            next++;
        }
    }

    /** The token as it is written in the document. */
    String raw(Token token) {
        return utf8(token.start(), token.end());
    }

    private IOException invalidValue() {
        int end = next;
        while (end < in.length && end < next + 32 && isWordCharacter(in[end])) {
            end++;
        }
        if (end == next) {
            end += Math.max(1, utf8Length(next));
        }
        return syntaxError(next, "invalid value " + utf8(next, end));
    }

    IOException unexpected(Token token) {
        return syntaxError(token.start(), "unexpected token " + raw(token));
    }

    private static IOException endOfInput() {
        return new ProtoJson.ProtoJsonException("proto: unexpected EOF");
    }

    private IOException syntaxError(int position, String message) {
        return new ProtoJson.ProtoJsonException("proto: syntax error " + place(position) + ": " + message);
    }

    /** A value that is JSON, but not what its field takes. */
    IOException invalid(Token token, String message) {
        return new ProtoJson.ProtoJsonException("proto: " + place(token.start()) + ": " + message);
    }

    private String place(int position) {
        int line = 1;
        int lineStart = 0;
        for (int i = 0; i < position; i++) {
            if (in[i] == '\n') {
                line++;
                lineStart = i + 1;
            }
        }
        String before = utf8(lineStart, position);
        return "(line " + line + ":" + (before.codePointCount(0, before.length()) + 1) + ")";
    }
}
