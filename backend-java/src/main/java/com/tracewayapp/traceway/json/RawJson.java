package com.tracewayapp.traceway.json;

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.core.JsonGenerator;
import com.fasterxml.jackson.core.JsonLocation;
import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.DeserializationContext;
import com.fasterxml.jackson.databind.JsonDeserializer;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.JsonSerializer;
import com.fasterxml.jackson.databind.SerializerProvider;
import com.fasterxml.jackson.databind.annotation.JsonDeserialize;
import com.fasterxml.jackson.databind.annotation.JsonSerialize;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;

/**
 * Go's {@code json.RawMessage} / {@code models.JSONText}: a JSON value kept as the text it arrived in. Numbers, key
 * order and duplicate keys survive; it serializes compacted and HTML-escaped, as Go's Marshal does. A field that was
 * absent is {@code null}; an explicit JSON {@code null} is the text {@code null}. Empty text is an empty JSONText: written as
 * {@code null}, stored as {@code {}}.
 */
@JsonSerialize(using = RawJson.Serializer.class)
@JsonDeserialize(using = RawJson.Deserializer.class)
public record RawJson(String text) {
    public static final RawJson EMPTY_OBJECT = new RawJson("{}");

    public static RawJson of(Object value) {
        return new RawJson(GoJson.encodeString(value));
    }

    @JsonIgnore
    public byte[] bytes() {
        return text.getBytes(StandardCharsets.UTF_8);
    }

    /** {@code json.Unmarshal(raw, &value)}; a null RawJson fails like empty input. */
    public static <T> T decode(RawJson raw, Class<T> type) throws IOException {
        if (raw == null || raw.text.isEmpty()) {
            throw new IOException("unexpected end of JSON input");
        }
        T v = GoJson.decode(raw.bytes(), type);
        return v != null ? v : GoJson.decode("{}", type);
    }

    /** The parsed value, or null when the text is not one JSON value. */
    public static JsonNode treeOrNull(RawJson raw) {
        if (raw == null || raw.text.isEmpty()) {
            return null;
        }
        try {
            return GoJson.tree(raw.bytes());
        } catch (IOException e) {
            return null;
        }
    }

    /** Whether both hold the same JSON value; false when either is not valid. Numbers compare as Go's float64. */
    public static boolean sameValue(RawJson a, RawJson b) {
        JsonNode left = treeOrNull(a);
        JsonNode right = treeOrNull(b);
        return left != null && right != null && left.equals((x, y) -> x.equals(y)
                || x.isNumber() && y.isNumber() && x.doubleValue() == y.doubleValue() ? 0 : 1, right);
    }

    /** {@code json.Compact} plus the HTML escaping Marshal applies to a RawMessage. */
    public static String compact(String s) {
        StringBuilder b = new StringBuilder(s.length());
        boolean inString = false;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (inString && c == '\\' && i + 1 < s.length()) {
                b.append(c).append(s.charAt(++i));
                continue;
            }
            if (c == '"') {
                inString = !inString;
            }
            if (!inString && (c == ' ' || c == '\n' || c == '\r' || c == '\t')) {
                continue;
            }
            switch (c) {
                case '<' -> b.append("\\u003c");
                case '>' -> b.append("\\u003e");
                case '&' -> b.append("\\u0026");
                case '\u2028' -> b.append("\\u2028");
                case '\u2029' -> b.append("\\u2029");
                default -> b.append(c);
            }
        }
        return b.toString();
    }

    static final class Serializer extends JsonSerializer<RawJson> {
        @Override
        public void serialize(RawJson v, JsonGenerator gen, SerializerProvider p) throws IOException {
            gen.writeRawValue(v.text.isEmpty() ? "null" : compact(v.text));
        }
    }

    static final class Deserializer extends JsonDeserializer<RawJson> {
        @Override
        public RawJson deserialize(JsonParser p, DeserializationContext ctxt) throws IOException {
            Object source = p.currentTokenLocation().contentReference().getRawContent();
            JsonLocation from = p.currentTokenLocation();
            p.skipChildren();
            p.finishToken();
            JsonLocation to = p.currentLocation();
            if (source instanceof byte[] b && from.getByteOffset() >= 0) {
                int base = Math.max(0, p.currentTokenLocation().contentReference().contentOffset());
                byte[] cut = Arrays.copyOfRange(b, base + (int) from.getByteOffset(), base + (int) to.getByteOffset());
                return new RawJson(new String(cut, StandardCharsets.UTF_8).trim());
            }
            if (source instanceof String s && from.getCharOffset() >= 0) {
                return new RawJson(s.substring((int) from.getCharOffset(), (int) to.getCharOffset()).trim());
            }
            throw new IOException("RawJson needs an in-memory source");
        }

        @Override
        public RawJson getNullValue(DeserializationContext ctxt) {
            return new RawJson("null");
        }

        @Override
        public Object getAbsentValue(DeserializationContext ctxt) {
            return null;
        }
    }
}
