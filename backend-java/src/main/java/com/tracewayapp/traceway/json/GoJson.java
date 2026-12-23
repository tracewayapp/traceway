package com.tracewayapp.traceway.json;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonSetter;
import com.fasterxml.jackson.annotation.Nulls;
import com.fasterxml.jackson.annotation.PropertyAccessor;
import com.fasterxml.jackson.annotation.JsonAutoDetect;
import com.fasterxml.jackson.core.JsonFactory;
import com.fasterxml.jackson.core.JsonGenerator;
import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.JsonToken;
import com.fasterxml.jackson.core.StreamReadConstraints;
import com.fasterxml.jackson.core.StreamReadFeature;
import com.fasterxml.jackson.core.json.JsonReadFeature;
import com.fasterxml.jackson.core.json.JsonWriteFeature;
import com.fasterxml.jackson.databind.DeserializationContext;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonDeserializer;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.JsonSerializer;
import com.fasterxml.jackson.databind.MapperFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.databind.SerializerProvider;
import com.fasterxml.jackson.databind.cfg.CoercionAction;
import com.fasterxml.jackson.databind.cfg.CoercionInputShape;
import com.fasterxml.jackson.databind.deser.std.NumberDeserializers;
import com.fasterxml.jackson.databind.deser.std.StringDeserializer;
import com.fasterxml.jackson.databind.json.JsonMapper;
import com.fasterxml.jackson.databind.module.SimpleModule;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fasterxml.jackson.databind.type.LogicalType;
import com.tracewayapp.traceway.util.GoFloat;

import java.io.IOException;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Map;
import java.util.TreeMap;

/**
 * JSON exactly as Go's encoding/json and gin write and read it.
 *
 * <ul>
 *   <li>Records serialize in component order (Go struct field order); {@link Map}s are sorted by key (Go sorts map
 *       keys, so {@code gin.H} output is sorted).</li>
 *   <li>{@link Instant} is RFC 3339 with nanoseconds and trailing zeros trimmed, always {@code Z}
 *       ({@code time.RFC3339Nano}); {@link OffsetDateTime} keeps its offset.</li>
 *   <li>{@code double} uses Go's shortest formatting ({@code 1} not {@code 1.0}, {@code 1e+21}, {@code 1e-7}).</li>
 *   <li>{@code <}, {@code >}, {@code &}, U+2028 and U+2029 are escaped as gin's {@code c.JSON} does.</li>
 *   <li>A {@code null} {@link java.util.List} is Go's nil slice ({@code null}); an empty one is {@code []}.</li>
 *   <li>Decoding: unknown fields are ignored, names match case-insensitively, a string is never coerced into a
 *       number or boolean, and an absent or null {@code String} decodes to {@code ""} (Go's zero value). Mark a
 *       Go {@code *string} with {@link Nullable} to keep {@code null}. An {@code int} takes any 64-bit number
 *       ({@link IntegerDeserializer}).</li>
 * </ul>
 */
public final class GoJson {
    private GoJson() {}

    public static final ObjectMapper MAPPER = build(true);
    /** Like {@link #MAPPER} but without HTML escaping: Go's {@code json.Encoder} with SetEscapeHTML(false). */
    public static final ObjectMapper MAPPER_NO_HTML_ESCAPE = build(false);

    private static ObjectMapper build(boolean escapeHtml) {
        JsonFactory factory = JsonFactory.builder()
                // encoding/json nests 10000 deep and has no limit on a string or a number.
                .streamReadConstraints(StreamReadConstraints.builder().maxNestingDepth(10000)
                        .maxStringLength(Integer.MAX_VALUE).maxNumberLength(Integer.MAX_VALUE).build())
                .enable(StreamReadFeature.INCLUDE_SOURCE_IN_LOCATION)
                .disable(JsonReadFeature.ALLOW_NON_NUMERIC_NUMBERS)
                .enable(JsonWriteFeature.COMBINE_UNICODE_SURROGATES_IN_UTF8)
                .build();
        factory.setCharacterEscapes(new GoCharacterEscapes(escapeHtml));
        JsonMapper mapper = JsonMapper.builder(factory)
                .enable(MapperFeature.ACCEPT_CASE_INSENSITIVE_PROPERTIES)
                .disable(MapperFeature.AUTO_DETECT_IS_GETTERS)
                .disable(MapperFeature.ALLOW_COERCION_OF_SCALARS)
                .disable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
                .disable(DeserializationFeature.ACCEPT_FLOAT_AS_INT)
                .disable(DeserializationFeature.FAIL_ON_NULL_FOR_PRIMITIVES)
                .disable(DeserializationFeature.ADJUST_DATES_TO_CONTEXT_TIME_ZONE)
                .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
                .enable(SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS)
                .disable(SerializationFeature.FAIL_ON_EMPTY_BEANS)
                .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS)
                .disable(JsonGenerator.Feature.AUTO_CLOSE_TARGET)
                .visibility(PropertyAccessor.FIELD, JsonAutoDetect.Visibility.NONE)
                .build();
        for (LogicalType t : new LogicalType[] {LogicalType.Integer, LogicalType.Float, LogicalType.Boolean}) {
            mapper.coercionConfigFor(t).setCoercion(CoercionInputShape.String, CoercionAction.Fail);
            mapper.coercionConfigFor(t).setCoercion(CoercionInputShape.EmptyString, CoercionAction.Fail);
        }
        mapper.coercionConfigFor(LogicalType.Integer).setCoercion(CoercionInputShape.Float, CoercionAction.Fail);
        mapper.coercionConfigFor(LogicalType.Textual).setCoercion(CoercionInputShape.Integer, CoercionAction.Fail);
        mapper.coercionConfigFor(LogicalType.Textual).setCoercion(CoercionInputShape.Float, CoercionAction.Fail);
        mapper.coercionConfigFor(LogicalType.Textual).setCoercion(CoercionInputShape.Boolean, CoercionAction.Fail);
        mapper.configOverride(String.class).setSetterInfo(JsonSetter.Value.forValueNulls(Nulls.AS_EMPTY));
        mapper.setDefaultPropertyInclusion(JsonInclude.Value.construct(JsonInclude.Include.ALWAYS, JsonInclude.Include.ALWAYS));

        SimpleModule module = new SimpleModule("go");
        module.addSerializer(Instant.class, new InstantSerializer());
        module.addSerializer(OffsetDateTime.class, new OffsetDateTimeSerializer());
        module.addSerializer(Double.class, new DoubleSerializer());
        module.addSerializer(double.class, new DoubleSerializer());
        module.addSerializer(Float.class, new FloatSerializer());
        module.addSerializer(float.class, new FloatSerializer());
        module.addDeserializer(Instant.class, new InstantDeserializer());
        module.addDeserializer(String.class, new UnicodeStringDeserializer());
        module.addDeserializer(int.class, new IntegerDeserializer<>(int.class));
        module.addDeserializer(Integer.class, new IntegerDeserializer<>(Integer.class));
        module.addDeserializer(long.class, new IntegerDeserializer<>(long.class));
        module.addDeserializer(Long.class, new IntegerDeserializer<>(Long.class));
        module.addDeserializer(double.class, new FiniteDoubleDeserializer(double.class, 0d));
        module.addDeserializer(Double.class, new FiniteDoubleDeserializer(Double.class, null));
        module.addDeserializer(OffsetDateTime.class, new OffsetDateTimeDeserializer());
        module.addDeserializer(java.util.UUID.class, new UuidDeserializer());
        mapper.registerModule(module);
        return mapper;
    }

    /** {@code c.JSON} body bytes: compact, HTML-escaped, no trailing newline. */
    public static byte[] encode(Object value) {
        try {
            return MAPPER.writeValueAsBytes(value);
        } catch (JsonProcessingException e) {
            throw new IllegalArgumentException("json: " + e.getOriginalMessage(), e);
        }
    }

    public static String encodeString(Object value) {
        return new String(encode(value), StandardCharsets.UTF_8);
    }

    public static <T> T decode(byte[] data, Class<T> type) throws IOException {
        return MAPPER.readValue(data, type);
    }

    public static <T> T decode(String data, Class<T> type) throws IOException {
        return MAPPER.readValue(data, type);
    }

    public static <T> T decode(byte[] data, com.fasterxml.jackson.core.type.TypeReference<T> type) throws IOException {
        return MAPPER.readValue(data, type);
    }

    public static JsonNode tree(byte[] data) throws IOException {
        return MAPPER.readTree(data);
    }

    /** An object node that keeps insertion order, for output that is a Go struct rather than a map. */
    public static ObjectNode object() {
        return MAPPER.createObjectNode();
    }

    /**
     * {@code gin.H}: a map serialized with sorted keys. Arguments alternate key, value.
     */
    public static Map<String, Object> h(Object... keyValues) {
        if (keyValues.length % 2 != 0) {
            throw new IllegalArgumentException("h() takes key/value pairs");
        }
        Map<String, Object> map = new TreeMap<>();
        for (int i = 0; i < keyValues.length; i += 2) {
            map.put((String) keyValues[i], keyValues[i + 1]);
        }
        return map;
    }

    /** {@code {"error": message}}, the body of every handled 4xx in the Go server. */
    public static Map<String, Object> error(String message) {
        return h("error", message);
    }

    // ---- time ----------------------------------------------------------------------------------------------

    /** Go's {@code time.RFC3339Nano} for a UTC instant. */
    public static String formatTime(Instant t) {
        return formatTime(t.atOffset(ZoneOffset.UTC));
    }

    /** Go's {@code time.RFC3339Nano}: fraction trimmed of trailing zeros, {@code Z} for a zero offset. */
    public static String formatTime(OffsetDateTime t) {
        StringBuilder b = new StringBuilder(35);
        int year = t.getYear();
        if (year < 0 || year > 9999) {
            throw new IllegalArgumentException("Time.MarshalJSON: year outside of range [0,9999]");
        }
        pad(b, year, 4).append('-');
        pad(b, t.getMonthValue(), 2).append('-');
        pad(b, t.getDayOfMonth(), 2).append('T');
        pad(b, t.getHour(), 2).append(':');
        pad(b, t.getMinute(), 2).append(':');
        pad(b, t.getSecond(), 2);
        int nanos = t.getNano();
        if (nanos != 0) {
            String frac = String.format("%09d", nanos);
            int end = frac.length();
            while (end > 0 && frac.charAt(end - 1) == '0') {
                end--;
            }
            b.append('.').append(frac, 0, end);
        }
        int offset = t.getOffset().getTotalSeconds();
        if (offset == 0) {
            b.append('Z');
        } else {
            b.append(offset < 0 ? '-' : '+');
            int abs = Math.abs(offset) / 60;
            pad(b, abs / 60, 2).append(':');
            pad(b, abs % 60, 2);
        }
        return b.toString();
    }

    private static StringBuilder pad(StringBuilder b, int v, int width) {
        String s = Integer.toString(v);
        for (int i = s.length(); i < width; i++) {
            b.append('0');
        }
        return b.append(s);
    }

    /** Go's {@code time.Time.UnmarshalJSON}: RFC 3339 with an optional fraction. */
    public static OffsetDateTime parseTime(String s) {
        return GoTime.parse(s);
    }

    // ---- numbers -------------------------------------------------------------------------------------------

    /** Go's encoding/json float64 format. Throws for NaN and infinities, as Go's Marshal fails. */
    public static String formatFloat(double f) {
        if (Double.isNaN(f) || Double.isInfinite(f)) {
            throw new IllegalArgumentException("json: unsupported value: " + goSpecial(f));
        }
        return formatFloat(f, false);
    }

    private static String goSpecial(double f) {
        return Double.isNaN(f) ? "NaN" : (f > 0 ? "+Inf" : "-Inf");
    }

    /** strconv.FormatFloat(f, 'f' or 'e', -1, 64) with encoding/json's choice of format and exponent cleanup. */
    static String formatFloat(double f, boolean float32) {
        boolean negative = (Double.doubleToRawLongBits(f) < 0);
        double abs = Math.abs(f);
        if (abs == 0) {
            return negative ? "-0" : "0";
        }
        BigDecimal dec = float32 ? GoFloat.shortest((float) abs) : GoFloat.shortest(abs);
        StringBuilder out = new StringBuilder();
        if (negative) {
            out.append('-');
        }
        boolean exponent = float32 ? ((float) abs < 1e-6f || (float) abs >= 1e21f) : (abs < 1e-6 || abs >= 1e21);
        if (!exponent) {
            out.append(dec.toPlainString());
            return out.toString();
        }
        String digits = dec.unscaledValue().toString();
        int exp = digits.length() - 1 - dec.scale();
        out.append(digits.charAt(0));
        if (digits.length() > 1) {
            out.append('.').append(digits, 1, digits.length());
        }
        out.append('e').append(exp < 0 ? '-' : '+');
        int absExp = Math.abs(exp);
        if (absExp < 10 && exp >= 0) {
            out.append('0');
        }
        out.append(absExp);
        return out.toString();
    }

    static final class DoubleSerializer extends JsonSerializer<Double> {
        @Override
        public void serialize(Double value, JsonGenerator gen, SerializerProvider serializers) throws IOException {
            if (value.isNaN() || value.isInfinite()) {
                throw JsonMappingExceptionHolder.unsupported(gen, goSpecial(value));
            }
            gen.writeNumber(formatFloat(value, false));
        }
    }

    static final class FloatSerializer extends JsonSerializer<Float> {
        @Override
        public void serialize(Float value, JsonGenerator gen, SerializerProvider serializers) throws IOException {
            if (value.isNaN() || value.isInfinite()) {
                throw JsonMappingExceptionHolder.unsupported(gen, goSpecial(value));
            }
            gen.writeNumber(formatFloat(value, true));
        }
    }

    static final class InstantSerializer extends JsonSerializer<Instant> {
        @Override
        public void serialize(Instant value, JsonGenerator gen, SerializerProvider serializers) throws IOException {
            gen.writeString(formatTime(value));
        }
    }

    static final class OffsetDateTimeSerializer extends JsonSerializer<OffsetDateTime> {
        @Override
        public void serialize(OffsetDateTime value, JsonGenerator gen, SerializerProvider serializers) throws IOException {
            gen.writeString(formatTime(value));
        }
    }

    /** Go reads an escaped half of a surrogate pair as U+FFFD. */
    static final class UnicodeStringDeserializer extends StringDeserializer {
        @Override
        public String deserialize(JsonParser p, DeserializationContext ctxt) throws IOException {
            String text = super.deserialize(p, ctxt);
            for (int i = 0; text != null && i < text.length(); i++) {
                if (Character.isSurrogate(text.charAt(i))) {
                    return whole(text);
                }
            }
            return text;
        }

        private static String whole(String text) {
            StringBuilder out = new StringBuilder(text.length());
            text.codePoints().forEach(c -> out.appendCodePoint(c >= 0xD800 && c <= 0xDFFF ? 0xFFFD : c));
            return out.toString();
        }
    }

    /** A number past the range of a double does not fit one, rather than being infinite. */
    static final class FiniteDoubleDeserializer extends NumberDeserializers.DoubleDeserializer {
        FiniteDoubleDeserializer(Class<Double> type, Double missing) {
            super(type, missing);
        }

        @Override
        public Double deserialize(JsonParser p, DeserializationContext ctxt) throws IOException {
            Double value = super.deserialize(p, ctxt);
            if (value != null && value.isInfinite()) {
                throw ctxt.weirdNumberException(value, Double.class, "out of range");
            }
            return value;
        }
    }

    static final class InstantDeserializer extends JsonDeserializer<Instant> {
        @Override
        public Instant deserialize(JsonParser p, DeserializationContext ctxt) throws IOException {
            if (p.currentToken() != JsonToken.VALUE_STRING) {
                return (Instant) ctxt.handleUnexpectedToken(Instant.class, p);
            }
            try {
                return parseTime(p.getText()).toInstant();
            } catch (IllegalArgumentException e) {
                throw ctxt.weirdStringException(p.getText(), Instant.class, e.getMessage());
            }
        }
    }

    static final class OffsetDateTimeDeserializer extends JsonDeserializer<OffsetDateTime> {
        @Override
        public OffsetDateTime deserialize(JsonParser p, DeserializationContext ctxt) throws IOException {
            if (p.currentToken() != JsonToken.VALUE_STRING) {
                return (OffsetDateTime) ctxt.handleUnexpectedToken(OffsetDateTime.class, p);
            }
            try {
                return parseTime(p.getText());
            } catch (IllegalArgumentException e) {
                throw ctxt.weirdStringException(p.getText(), OffsetDateTime.class, e.getMessage());
            }
        }
    }

    /** google/uuid's text forms: with or without dashes, in braces, as a urn. */
    static final class UuidDeserializer extends JsonDeserializer<java.util.UUID> {
        @Override
        public java.util.UUID deserialize(JsonParser p, DeserializationContext ctxt) throws IOException {
            if (p.currentToken() != JsonToken.VALUE_STRING) {
                return (java.util.UUID) ctxt.handleUnexpectedToken(java.util.UUID.class, p);
            }
            java.util.UUID id = com.tracewayapp.traceway.util.Uuids.parse(p.getText());
            if (id == null) {
                throw ctxt.weirdStringException(p.getText(), java.util.UUID.class, "invalid UUID");
            }
            return id;
        }
    }

    static final class JsonMappingExceptionHolder {
        static IOException unsupported(JsonGenerator gen, String what) {
            return new com.fasterxml.jackson.core.JsonGenerationException("json: unsupported value: " + what, gen);
        }
    }
}
