package com.tracewayapp.traceway.json;

import com.fasterxml.jackson.annotation.JsonIgnore;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import tools.jackson.core.JacksonException;
import tools.jackson.core.JsonGenerator;
import tools.jackson.core.JsonParser;
import tools.jackson.core.JsonToken;
import tools.jackson.core.TokenStreamLocation;
import tools.jackson.core.exc.UnexpectedEndOfInputException;
import tools.jackson.databind.DeserializationContext;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.SerializationContext;
import tools.jackson.databind.ValueDeserializer;
import tools.jackson.databind.ValueSerializer;
import tools.jackson.databind.annotation.JsonDeserialize;
import tools.jackson.databind.annotation.JsonSerialize;

/**
 * A JSON value kept as the text it arrived in, so numbers and the order of keys survive. It is written compacted. A field that was
 * absent is {@code null}; an explicit JSON {@code null} is the text {@code null}. Empty text is written as
 * {@code null}, stored as {@code {}}.
 */
@JsonSerialize(using = RawJson.Serializer.class)
@JsonDeserialize(using = RawJson.Deserializer.class)
public record RawJson(String text) {
    public static final RawJson EMPTY_OBJECT = new RawJson("{}");

    public static RawJson of(Object value) {
        return new RawJson(Json.encodeString(value));
    }

    @JsonIgnore
    public byte[] bytes() {
        return text.getBytes(StandardCharsets.UTF_8);
    }

    /** {@code json.Unmarshal(raw, &value)}; a null RawJson fails like empty input. */
    public static <T> T decode(RawJson raw, Class<T> type) {
        if (raw == null || raw.text.isEmpty()) {
            throw new UnexpectedEndOfInputException(null, JsonToken.NOT_AVAILABLE, "unexpected end of JSON input");
        }
        T v = Json.decode(raw.bytes(), type);
        return v != null ? v : Json.decode("{}", type);
    }

    /** The parsed value, or null when the text is not one JSON value. */
    public static JsonNode treeOrNull(RawJson raw) {
        if (raw == null || raw.text.isEmpty()) {
            return null;
        }
        try {
            return Json.tree(raw.bytes());
        } catch (JacksonException e) {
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

    /** The text without the whitespace between its tokens. */
    public static String compact(String s) {
        StringBuilder compacted = null;
        boolean inString = false;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '"') {
                inString = !inString;
            }
            if (!inString && (c == ' ' || c == '\n' || c == '\r' || c == '\t')) {
                if (compacted == null) {
                    compacted = new StringBuilder(s.length()).append(s, 0, i);
                }
                continue;
            }
            if (compacted != null) {
                compacted.append(c);
            }
            if (inString && c == '\\' && i + 1 < s.length()) {
                i++;
                if (compacted != null) {
                    compacted.append(s.charAt(i));
                }
            }
        }
        return compacted == null ? s : compacted.toString();
    }

    static final class Serializer extends ValueSerializer<RawJson> {
        @Override
        public void serialize(RawJson v, JsonGenerator gen, SerializationContext p) {
            gen.writeRawValue(v.text.isEmpty() ? "null" : compact(v.text));
        }
    }

    static final class Deserializer extends ValueDeserializer<RawJson> {
        @Override
        public RawJson deserialize(JsonParser p, DeserializationContext ctxt) {
            Object source = p.currentTokenLocation().contentReference().getRawContent();
            TokenStreamLocation from = p.currentTokenLocation();
            p.skipChildren();
            p.finishToken();
            TokenStreamLocation to = p.currentLocation();
            if (!(source instanceof byte[] document)) {
                throw new IllegalStateException("RawJson is cut out of a document in bytes, not out of " + source);
            }
            int base = Math.max(0, p.currentTokenLocation().contentReference().contentOffset());
            byte[] cut = Arrays.copyOfRange(document, base + (int) from.getByteOffset(), base + (int) to.getByteOffset());
            return new RawJson(new String(cut, StandardCharsets.UTF_8).trim());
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
