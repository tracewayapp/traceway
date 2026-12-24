package com.tracewayapp.traceway.queries.logquery;

import com.tracewayapp.traceway.json.ComparedJson;
import com.tracewayapp.traceway.queries.text.GoStrings;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * Reads the JSON object of a log line. Its error texts are those of Go's {@code encoding/json}, as queries show and filter
 * them. Values are a Map in key order, a List, a String, a {@link Literal} or null.
 */
final class JsonText {
    /** A number as written, or {@code true} or {@code false}. */
    record Literal(String text) {
        @Override
        public String toString() {
            return text;
        }
    }

    static final class SyntaxException extends Exception {
        SyntaxException(String message) {
            super(message, null, false, false);
        }
    }

    private static final int MAX_DEPTH = 10_000;

    private final String text;
    private int at;
    private int depth;

    private JsonText(String text) {
        this.text = text;
    }

    @SuppressWarnings("unchecked")
    static Map<String, Object> object(String line) throws SyntaxException {
        JsonText reader = new JsonText(line);
        reader.skipSpace();
        if (reader.at == line.length()) {
            throw new SyntaxException("EOF");
        }
        Object value = reader.value();
        if (value == null) {
            throw new SyntaxException("the line is not a JSON object");
        }
        if (!(value instanceof Map)) {
            char first = value instanceof Literal literal ? literal.text.charAt(0) : 0;
            String kind = value instanceof List ? "array" : value instanceof String ? "string"
                : first == 't' || first == 'f' ? "bool" : "number";
            throw new SyntaxException("json: cannot unmarshal " + kind + " into Go value of type map[string]interface {}");
        }
        if (!com.tracewayapp.traceway.util.GoStrings.trimSpace(line.substring(reader.at)).isEmpty()) {
            throw new SyntaxException("the line holds more than one JSON value");
        }
        return (Map<String, Object>) value;
    }

    /** A value as a label shows it: text as it is, everything else as compact JSON with sorted keys. */
    static String show(Object value) {
        return switch (value) {
            case null -> "";
            case String s -> s;
            case Literal literal -> literal.text;
            default -> {
                StringBuilder out = new StringBuilder();
                write(out, value);
                yield out.toString();
            }
        };
    }

    private static void write(StringBuilder out, Object value) {
        switch (value) {
            case String s -> out.append(ComparedJson.text(s));
            case List<?> list -> {
                out.append('[');
                for (int i = 0; i < list.size(); i++) {
                    write(i == 0 ? out : out.append(','), list.get(i));
                }
                out.append(']');
            }
            case Map<?, ?> map -> {
                out.append('{');
                boolean isFirst = true;
                for (Map.Entry<?, ?> entry : map.entrySet()) {
                    write(isFirst ? out : out.append(','), entry.getKey());
                    write(out.append(':'), entry.getValue());
                    isFirst = false;
                }
                out.append('}');
            }
            case null, default -> out.append(value);
        }
    }

    private void skipSpace() {
        while (at < text.length() && " \t\r\n".indexOf(text.charAt(at)) >= 0) {
            at++;
        }
    }

    private static SyntaxException endOfText() {
        return new SyntaxException("unexpected EOF");
    }

    private SyntaxException invalid(String where) {
        return new SyntaxException("invalid character " + GoStrings.quoteRune(text.codePointAt(at)) + " " + where);
    }

    /** The next character after any space. */
    private char next() throws SyntaxException {
        skipSpace();
        return current();
    }

    private char current() throws SyntaxException {
        if (at >= text.length()) {
            throw endOfText();
        }
        return text.charAt(at);
    }

    private Object value() throws SyntaxException {
        char c = next();
        return switch (c) {
            case '{' -> object();
            case '[' -> array();
            case '"' -> string();
            case 't' -> literal("true");
            case 'f' -> literal("false");
            case 'n' -> {
                literal("null");
                yield null;
            }
            default -> {
                if (c != '-' && (c < '0' || c > '9')) {
                    throw invalid("looking for beginning of value");
                }
                yield number();
            }
        };
    }

    private void enter() throws SyntaxException {
        if (++depth > MAX_DEPTH) {
            throw new SyntaxException("exceeded max depth");
        }
        at++;
    }

    private Map<String, Object> object() throws SyntaxException {
        enter();
        Map<String, Object> object = new TreeMap<>(GoStrings::compare);
        boolean isEmpty = next() == '}';
        while (!isEmpty) {
            if (next() != '"') {
                throw invalid("looking for beginning of object key string");
            }
            String key = string();
            if (next() != ':') {
                throw invalid("after object key");
            }
            at++;
            object.put(key, value());
            char c = next();
            if (c == '}') {
                break;
            }
            if (c != ',') {
                throw invalid("after object key:value pair");
            }
            at++;
        }
        at++;
        depth--;
        return object;
    }

    private List<Object> array() throws SyntaxException {
        enter();
        List<Object> array = new ArrayList<>();
        boolean isEmpty = next() == ']';
        while (!isEmpty) {
            array.add(value());
            char c = next();
            if (c == ']') {
                break;
            }
            if (c != ',') {
                throw invalid("after array element");
            }
            at++;
        }
        at++;
        depth--;
        return array;
    }

    private Literal literal(String word) throws SyntaxException {
        for (int i = 0; i < word.length(); i++, at++) {
            if (current() != word.charAt(i)) {
                throw invalid("in literal " + word + " (expecting '" + word.charAt(i) + "')");
            }
        }
        return new Literal(word);
    }

    private boolean skipDigits() {
        int start = at;
        while (at < text.length() && text.charAt(at) >= '0' && text.charAt(at) <= '9') {
            at++;
        }
        return at > start;
    }

    private void digits() throws SyntaxException {
        if (!skipDigits()) {
            current();
            throw invalid("in numeric literal");
        }
    }

    private Literal number() throws SyntaxException {
        int start = at;
        if (current() == '-') {
            at++;
        }
        if (at < text.length() && text.charAt(at) == '0') {
            at++;
        } else {
            digits();
        }
        if (at < text.length() && text.charAt(at) == '.') {
            at++;
            digits();
        }
        if (at < text.length() && (text.charAt(at) == 'e' || text.charAt(at) == 'E')) {
            at++;
            char sign = current();
            if (sign == '+' || sign == '-') {
                at++;
            }
            digits();
        }
        return new Literal(text.substring(start, at));
    }

    private String string() throws SyntaxException {
        at++;
        StringBuilder out = new StringBuilder();
        while (true) {
            char c = current();
            if (c == '"') {
                at++;
                return GoStrings.toValidUtf8(out.toString());
            }
            if (c == '\\') {
                escape(out);
                continue;
            }
            if (c < ' ') {
                throw invalid("in string");
            }
            out.append(c);
            at++;
        }
    }

    private void escape(StringBuilder out) throws SyntaxException {
        if (at + 1 >= text.length()) {
            throw endOfText();
        }
        char c = text.charAt(at + 1);
        if (c == 'u') {
            int unit = unicode();
            if (Character.isHighSurrogate((char) unit) && text.startsWith("\\u", at)) {
                int before = at;
                int low = unicode();
                if (Character.isLowSurrogate((char) low)) {
                    out.append((char) unit).append((char) low);
                    return;
                }
                at = before;
            }
            out.append(Character.isSurrogate((char) unit) ? '\ufffd' : (char) unit);
            return;
        }
        int known = "bfnrt\\/\"".indexOf(c);
        if (known < 0) {
            throw invalidEscape(2);
        }
        out.append("\b\f\n\r\t\\/\"".charAt(known));
        at += 2;
    }

    private int unicode() throws SyntaxException {
        int value = 0;
        for (int i = at + 2; i < at + 6; i++) {
            if (i >= text.length()) {
                throw endOfText();
            }
            int digit = text.charAt(i) < 0x80 ? Character.digit(text.charAt(i), 16) : -1;
            if (digit < 0) {
                throw invalidEscape(6);
            }
            value = value << 4 | digit;
        }
        at += 6;
        return value;
    }

    private SyntaxException invalidEscape(int length) {
        byte[] bytes = GoStrings.toBytes(text.substring(at, Math.min(text.length(), at + length)));
        String sequence = GoStrings.fromBytes(bytes, 0, Math.min(length, bytes.length));
        boolean isPlain = GoStrings.isValidUtf8(sequence)
            && sequence.codePoints().allMatch(c -> c != '`' && c != ' ' && c != 0xfffd && GoStrings.isPrint(c));
        return new SyntaxException("invalid escape sequence " + (isPlain ? "`" + sequence + "`" : GoStrings.quote(sequence)) + " in string");
    }
}
