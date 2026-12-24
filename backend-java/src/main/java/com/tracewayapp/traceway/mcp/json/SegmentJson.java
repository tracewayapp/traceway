package com.tracewayapp.traceway.mcp.json;

import com.tracewayapp.traceway.json.GoJson;
import com.tracewayapp.traceway.util.GoQuote;
import com.tracewayapp.traceway.util.Uuids;

import java.lang.reflect.ParameterizedType;
import java.lang.reflect.Type;
import java.nio.charset.StandardCharsets;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * JSON as the decoder of Go's MCP SDK reads it ({@code segmentio/encoding/json}): the same documents are accepted, and
 * a refusal carries the same text, which MCP clients see in answers. A document is read twice, first for its syntax
 * and then into a value.
 */
public final class SegmentJson {
    private static final int MAX_DEPTH = 1000;
    /** An error quotes this much of the input. */
    private static final int SHOWN = 32;

    private final byte[] b;

    private SegmentJson(byte[] value) {
        this.b = value;
    }

    /** The first value of the data. */
    public static SegmentJson read(byte[] data) throws JsonReadException {
        checkDepth(data);
        SegmentJson document = new SegmentJson(data);
        int start = document.skipSpace(0);
        if (start == data.length) {
            throw new JsonReadException("EOF");
        }
        try {
            return new SegmentJson(Arrays.copyOfRange(data, start, document.value(start)));
        } catch (Syntax e) {
            throw new JsonReadException(e.rest == data.length ? "unexpected EOF" : e.getMessage());
        }
    }

    public static <T> T decode(byte[] data, Class<T> type) throws JsonReadException {
        return read(data).decode(type);
    }

    /**
     * The value as a type: a record, String, Long, Double, Boolean, {@link RawJson}, {@code Object} (maps, lists,
     * strings, doubles and booleans), or a list or map of those.
     */
    public <T> T decode(Class<T> type) throws JsonReadException {
        try {
            return type.cast(decode(0, type, GoInt.Width.INT));
        } catch (Mismatch e) {
            throw new JsonReadException(e.getMessage());
        }
    }

    /** An object whose numbers keep their spelling; null for {@code null}. */
    @SuppressWarnings("unchecked")
    public Map<String, Object> decodeObject() throws JsonReadException {
        if (startsWith(0, "null")) {
            return null;
        }
        if (b[0] != '{') {
            throw new JsonReadException(new Mismatch(quoted(0, b.length), ANY_MAP).getMessage());
        }
        return (Map<String, Object>) tree(0);
    }

    /** The elements when the value is an array, else null. */
    public List<RawJson> elements() {
        return b[0] == '[' ? items(0).stream().map(this::raw).toList() : null;
    }

    public RawJson raw() {
        return new RawJson(b);
    }

    private RawJson raw(Span span) {
        return new RawJson(Arrays.copyOfRange(b, span.start, span.end));
    }

    private static void checkDepth(byte[] data) throws JsonReadException {
        int depth = 0;
        boolean inString = false;
        boolean escaped = false;
        for (byte c : data) {
            if (inString) {
                if (escaped) {
                    escaped = false;
                } else if (c == '\\') {
                    escaped = true;
                } else if (c == '"') {
                    inString = false;
                }
            } else if (c == '"') {
                inString = true;
            } else if (c == '{' || c == '[') {
                if (++depth > MAX_DEPTH) {
                    throw new JsonReadException("json: exceeded maximum nesting depth of " + MAX_DEPTH);
                }
            } else if ((c == '}' || c == ']') && depth > 0) {
                depth--;
            }
        }
    }

    // ---- syntax: each method returns the position after what it read ----------------------------------------

    private record Span(int start, int end) {}

    private static final class Syntax extends Exception {
        /** Where Go stopped reading; at the end of the data the error reads as a truncated document. */
        private final int rest;

        Syntax(String message, int rest) {
            super(message, null, false, false);
            this.rest = rest;
        }
    }

    private Syntax syntax(int at, String message, int rest) {
        return new Syntax("json: " + message + ": " + shown(at, b.length), rest);
    }

    private int skipSpace(int i) {
        while (i < b.length && (b[i] == ' ' || b[i] == '\t' || b[i] == '\n' || b[i] == '\r')) {
            i++;
        }
        return i;
    }

    private int value(int i) throws Syntax {
        if (i == b.length) {
            throw syntax(i, "unexpected end of JSON input", i);
        }
        return switch (b[i]) {
            case '{' -> composite(i, true);
            case '[' -> composite(i, false);
            case '"' -> string(i);
            case 'n' -> word(i, "null");
            case 't' -> word(i, "true");
            case 'f' -> word(i, "false");
            case '-', '0', '1', '2', '3', '4', '5', '6', '7', '8', '9' -> number(i);
            default -> throw syntax(i, "invalid character '" + character(i) + "' looking for beginning of value", i);
        };
    }

    private int word(int i, String word) throws Syntax {
        if (startsWith(i, word)) {
            return i + word.length();
        }
        throw b.length - i < word.length()
                ? syntax(i, "unexpected end of JSON input", b.length)
                : syntax(i, "expected '" + word + "' but found invalid token", i);
    }

    private int number(int start) throws Syntax {
        int end = b.length;
        int i = b[start] == '-' ? start + 1 : start;
        if (i == end) {
            throw syntax(start, "missing number value after sign", end);
        }
        if (!digit(i)) {
            throw syntax(start, "expected digit but got '" + character(i) + "'", i);
        }
        if (b[i] == '0') {
            i++;
            if (i == end || b[i] != '.' && b[i] != 'e' && b[i] != 'E') {
                return i;
            }
        }
        i = skipDigits(i);
        if (i < end && b[i] == '.') {
            if (++i == end) {
                throw syntax(start, "expected decimal part after '.'", end);
            }
            if (!digit(i)) {
                throw syntax(start, "expected digit but found '" + character(i) + "'", i);
            }
            i = skipDigits(i);
        }
        if (i < end && (b[i] == 'e' || b[i] == 'E')) {
            i++;
            if (i < end && (b[i] == '+' || b[i] == '-')) {
                i++;
            }
            if (i == end) {
                throw syntax(start, "missing exponent in number", end);
            }
            if (!digit(i)) {
                throw syntax(start, "expected digit but found '" + character(i) + "'", end);
            }
            i = skipDigits(i);
        }
        return i;
    }

    private boolean digit(int i) {
        return i < b.length && b[i] >= '0' && b[i] <= '9';
    }

    private int skipDigits(int i) {
        while (digit(i)) {
            i++;
        }
        return i;
    }

    private int string(int start) throws Syntax {
        int end = b.length;
        if (end - start < 2) {
            throw syntax(start, "unexpected end of JSON input", end);
        }
        if (b[start] != '"') {
            throw syntax(start, "expected '\"' at the beginning of a string value", start);
        }
        if (!closes(start)) {
            throw syntax(start, "missing '\"' at the end of a string value", end);
        }
        for (int i = start + 1; i < end; i++) {
            if (b[i] == '"') {
                return i + 1;
            }
            if (b[i] >= 0 && b[i] < ' ') {
                throw badEscape(start, i);
            }
            if (b[i] == '\\' && ++i < end) {
                if (b[i] == 'u') {
                    unicode(i + 1);
                    i += 4;
                } else if ("\"\\/nrtfb".indexOf(b[i]) < 0) {
                    throw badEscape(start, i);
                }
            }
        }
        throw syntax(start, "missing '\"' at the end of a string value", end);
    }

    private boolean closes(int start) {
        for (int i = start + 1; i < b.length; i++) {
            if (b[i] == '"') {
                return true;
            }
        }
        return false;
    }

    private Syntax badEscape(int start, int at) {
        return syntax(start, "invalid character '" + character(at) + "' in string escape code", start);
    }

    private void unicode(int at) throws Syntax {
        if (b.length - at < 4) {
            throw syntax(at, "unicode code point must have at least 4 characters", b.length);
        }
        if (Character.digit(b[at], 16) < 0) {
            throw new Syntax("json: parsing unicode code point: json: expected hexadecimal digit but found '" + character(at)
                    + "': " + shown(at, at + 4) + ": " + shown(at, b.length), at + 4);
        }
        for (int i = at; i < at + 4; i++) {
            if (Character.digit(b[i], 16) < 0) {
                throw syntax(at, "invalid unicode code point", at + 4);
            }
        }
    }

    private int composite(int start, boolean object) throws Syntax {
        int end = b.length;
        if (end - start < 2) {
            throw syntax(start, "unexpected end of JSON input", end);
        }
        char close = object ? '}' : ']';
        int i = start + 1;
        for (boolean first = true; ; first = false) {
            i = skipSpace(i);
            if (i == end) {
                throw syntax(i, object ? "cannot decode object from empty input" : "missing closing ']' after array value", i);
            }
            if (b[i] == close) {
                return i + 1;
            }
            if (!first) {
                if (b[i] != ',') {
                    throw syntax(i, "expected ',' after " + (object ? "object field value" : "array element")
                            + " but found '" + character(i) + "'", i);
                }
                i = skipSpace(i + 1);
                if (i == end) {
                    throw syntax(i, "unexpected end of JSON input", i);
                }
                if (b[i] == close) {
                    throw syntax(i, "unexpected trailing comma after object field", i);
                }
            }
            if (object) {
                i = skipSpace(string(i));
                if (i == end) {
                    throw syntax(i, "unexpected EOF after object field key", i);
                }
                if (b[i] != ':') {
                    throw syntax(i, "expected ':' after object field key but found '" + character(i) + "'", i);
                }
                i = skipSpace(i + 1);
            }
            i = value(i);
        }
    }

    // ---- values: the syntax is known to be right ------------------------------------------------------------

    private static final String ANY_MAP = "map[string]interface {}";

    /** A value of another type than the field it is for (Go's {@code json.UnmarshalTypeError}). */
    private static final class Mismatch extends Exception {
        private final String value;
        private final String goType;
        private final String struct;
        private final String field;

        Mismatch(String value, String goType) {
            this(value, goType, "", "");
        }

        private Mismatch(String value, String goType, String struct, String field) {
            super(null, null, false, false);
            this.value = value;
            this.goType = goType;
            this.struct = struct;
            this.field = field;
        }

        Mismatch within(String outer, String key) {
            return new Mismatch(value, goType, outer + struct, field.isEmpty() ? key : key + "." + field);
        }

        @Override
        public String getMessage() {
            return "json: cannot unmarshal " + value + " into " + target() + " of type " + goType;
        }

        /** A path ending in a list index is taken for a list, not for a struct's field. */
        private String target() {
            if (struct.isEmpty() && field.isEmpty()) {
                return "Go value";
            }
            boolean element = field.substring(field.lastIndexOf('.') + 1).matches("[0-9]+");
            return (element ? "" : "Go struct field ") + struct + "." + field;
        }
    }

    private record Member(String key, Span value) {}

    private Object decode(int i, Type type, GoInt.Width width) throws Mismatch {
        if (type == RawJson.class) {
            return raw(new Span(i, end(i)));
        }
        if (startsWith(i, "null")) {
            return null;
        }
        if (type == Object.class) {
            return switch (b[i]) {
                case '{' -> map(i, Object.class);
                case '[' -> list(i, Object.class);
                case '"' -> text(i);
                case 't', 'f' -> b[i] == 't';
                default -> real(i);
            };
        }
        if (type == String.class) {
            if (b[i] != '"') {
                throw mismatch(i, "string");
            }
            return text(i);
        }
        if (type == boolean.class || type == Boolean.class) {
            if (b[i] != 't' && b[i] != 'f') {
                throw mismatch(i, "bool");
            }
            return b[i] == 't';
        }
        if (type == long.class || type == Long.class) {
            return integer(i, width);
        }
        if (type == double.class || type == Double.class) {
            return real(i);
        }
        if (type == UUID.class || type == OffsetDateTime.class) {
            return textValue(i, type);
        }
        if (type instanceof ParameterizedType generic) {
            Type element = generic.getActualTypeArguments()[generic.getActualTypeArguments().length - 1];
            return generic.getRawType() == List.class ? list(i, element) : map(i, element);
        }
        return struct(i, RecordShape.of((Class<?>) type));
    }

    private Object textValue(int i, Type type) throws Mismatch {
        boolean id = type == UUID.class;
        if (b[i] != '"') {
            throw mismatch(i, id ? "uuid.UUID" : "time.Time");
        }
        String text = text(i);
        try {
            Object value = id ? Uuids.parse(text) : GoJson.parseTime(text);
            if (value != null) {
                return value;
            }
        } catch (IllegalArgumentException e) {
            // reported like an unreadable id
        }
        throw mismatch(i, id ? "uuid.UUID" : "time.Time");
    }

    private Object struct(int i, RecordShape shape) throws Mismatch {
        if (b[i] != '{') {
            throw mismatch(i, shape.goName());
        }
        Map<String, Object> values = new HashMap<>();
        for (Member member : members(i)) {
            RecordShape.Field field = shape.field(member.key);
            if (field == null) {
                continue;
            }
            try {
                Object value = decode(member.value.start, field.type(), field.width());
                if (value != null) {
                    values.put(field.name(), value);
                }
            } catch (Mismatch e) {
                throw e.within(shape.goName(), member.key);
            }
        }
        return shape.build(values);
    }

    private Map<String, Object> map(int i, Type element) throws Mismatch {
        String goType = goType(element, "map[string]");
        if (b[i] != '{') {
            throw mismatch(i, goType);
        }
        Map<String, Object> values = new HashMap<>();
        for (Member member : members(i)) {
            try {
                Object value = decode(member.value.start, element, GoInt.Width.INT);
                values.put(member.key, value == null && element == String.class ? "" : value);
            } catch (Mismatch e) {
                throw e.within(goType, member.key);
            }
        }
        return values;
    }

    private List<Object> list(int i, Type element) throws Mismatch {
        String goType = goType(element, "[]");
        if (b[i] != '[') {
            throw mismatch(i, goType);
        }
        List<Object> values = new ArrayList<>();
        for (Span item : items(i)) {
            try {
                Object value = decode(item.start, element, GoInt.Width.INT);
                values.add(value == null ? zero(element) : value);
            } catch (Mismatch e) {
                throw e.within(goType, Integer.toString(values.size()));
            }
        }
        return values;
    }

    /** What Go leaves in a slice element that is null. */
    private static Object zero(Type element) {
        if (element == String.class) {
            return "";
        }
        if (element == Long.class) {
            return 0L;
        }
        return element instanceof Class<?> type && type.isRecord() && type != RawJson.class
                ? RecordShape.of(type).build(Map.of()) : null;
    }

    private static String goType(Type element, String prefix) {
        if (element == Object.class) {
            return prefix + "interface {}";
        }
        if (element == String.class) {
            return prefix + "string";
        }
        if (element == Long.class) {
            return prefix + "int";
        }
        if (element == Double.class) {
            return prefix + "float64";
        }
        if (element instanceof ParameterizedType generic) {
            Type inner = generic.getActualTypeArguments()[generic.getActualTypeArguments().length - 1];
            return goType(inner, prefix + (generic.getRawType() == List.class ? "[]" : "map[string]"));
        }
        return prefix + RecordShape.of((Class<?>) element).goName();
    }

    private long integer(int i, GoInt.Width width) throws Mismatch {
        boolean signed = width.minimum == null || width.minimum < 0;
        int end = i;
        if (signed && b[i] == '-') {
            end++;
        }
        int digits = end;
        end = skipDigits(end);
        if (end == digits) {
            throw mismatch(i, width.goName());
        }
        if (end < b.length && (b[end] == '.' || b[end] == 'e' || b[end] == 'E')) {
            throw new Mismatch(quoted(i, end(i)), width.goName());
        }
        try {
            long value = Long.parseLong(new String(b, i, end - i, StandardCharsets.US_ASCII));
            if (width.minimum != null && value < width.minimum || width.maximum != null && value > width.maximum) {
                throw new Mismatch("number " + shown(i, end) + " overflows", width.goName());
            }
            return value;
        } catch (NumberFormatException e) {
            throw new Mismatch("number " + shown(i, b.length) + " overflows", width.goName());
        }
    }

    private double real(int i) throws Mismatch {
        if (b[i] == '-' || digit(i)) {
            double value = Double.parseDouble(new String(b, i, end(i) - i, StandardCharsets.US_ASCII));
            if (!Double.isInfinite(value)) {
                return value;
            }
        }
        throw mismatch(i, "float64");
    }

    /** Any value, its numbers as they are spelled. */
    private Object tree(int i) {
        switch (b[i]) {
            case '{' -> {
                Map<String, Object> object = new HashMap<>();
                members(i).forEach(member -> object.put(member.key, tree(member.value.start)));
                return object;
            }
            case '[' -> {
                List<Object> array = new ArrayList<>();
                items(i).forEach(item -> array.add(tree(item.start)));
                return array;
            }
            case '"' -> {
                return text(i);
            }
            case 't', 'f' -> {
                return b[i] == 't';
            }
            case 'n' -> {
                return null;
            }
            default -> {
                return new JsonNumber(new String(b, i, end(i) - i, StandardCharsets.US_ASCII));
            }
        }
    }

    private int end(int i) {
        try {
            return value(i);
        } catch (Syntax e) {
            throw new IllegalStateException("value was read before: " + e.getMessage(), e);
        }
    }

    private List<Member> members(int start) {
        List<Member> members = new ArrayList<>();
        int i = skipSpace(start + 1);
        while (b[i] == '"') {
            String key = text(i);
            int value = skipSpace(skipSpace(end(i)) + 1);
            int end = end(value);
            members.add(new Member(key, new Span(value, end)));
            i = skipSpace(end);
            if (b[i] == ',') {
                i = skipSpace(i + 1);
            }
        }
        return members;
    }

    private List<Span> items(int start) {
        List<Span> items = new ArrayList<>();
        int i = skipSpace(start + 1);
        while (b[i] != ']') {
            int end = end(i);
            items.add(new Span(i, end));
            i = skipSpace(end);
            if (b[i] == ',') {
                i = skipSpace(i + 1);
            }
        }
        return items;
    }

    private String text(int start) {
        int end = end(start) - 1;
        String raw = new String(b, start + 1, end - start - 1, StandardCharsets.UTF_8);
        if (raw.indexOf('\\') < 0) {
            return raw;
        }
        StringBuilder out = new StringBuilder(raw.length());
        for (int i = 0; i < raw.length(); i++) {
            char c = raw.charAt(i);
            if (c != '\\') {
                out.append(c);
                continue;
            }
            c = raw.charAt(++i);
            switch (c) {
                case 'n' -> out.append('\n');
                case 'r' -> out.append('\r');
                case 't' -> out.append('\t');
                case 'b' -> out.append('\b');
                case 'f' -> out.append('\f');
                case 'u' -> {
                    char unit = codeUnit(raw, i + 1);
                    i += 4;
                    if (Character.isHighSurrogate(unit) && raw.startsWith("\\u", i + 1)
                            && Character.isLowSurrogate(codeUnit(raw, i + 3))) {
                        out.append(unit).append(codeUnit(raw, i + 3));
                        i += 6;
                    } else {
                        out.append(Character.isSurrogate(unit) ? '\uFFFD' : unit);
                    }
                }
                default -> out.append(c);
            }
        }
        return out.toString();
    }

    private static char codeUnit(String raw, int at) {
        return (char) Integer.parseInt(raw, at, at + 4, 16);
    }

    private Mismatch mismatch(int i, String goType) {
        return new Mismatch(quoted(i, b.length), goType);
    }

    private boolean startsWith(int i, String word) {
        if (b.length - i < word.length()) {
            return false;
        }
        for (int j = 0; j < word.length(); j++) {
            if (b[i + j] != word.charAt(j)) {
                return false;
            }
        }
        return true;
    }

    private char character(int i) {
        return (char) (b[i] & 0xFF);
    }

    private String shown(int from, int to) {
        String text = new String(b, from, Math.min(to - from, SHOWN), StandardCharsets.UTF_8);
        return to - from >= SHOWN ? text + "..." : text;
    }

    private String quoted(int from, int to) {
        return GoQuote.quote(shown(from, to));
    }
}
