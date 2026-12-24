package com.tracewayapp.traceway.json;

import java.util.UUID;
import com.tracewayapp.traceway.util.Uuids;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.annotation.JsonAutoDetect;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonSetter;
import com.fasterxml.jackson.annotation.Nulls;
import com.fasterxml.jackson.annotation.PropertyAccessor;
import com.fasterxml.jackson.core.JsonFactory;
import com.fasterxml.jackson.core.JsonGenerationException;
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

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.Map;
import java.util.TreeMap;

/**
 * The JSON of the API, of the stored documents and of the messages between instances. Clients, the CLI and databases
 * written by the Go server hold it to these rules:
 *
 * <ul>
 *   <li>Records are written in component order, maps sorted by key, so equal maps have equal text.</li>
 *   <li>Times are RFC 3339 with up to nine digits of a second; {@link OffsetDateTime} keeps its offset.</li>
 *   <li>A whole {@code double} is written without a fraction, since many clients read it into an integer.</li>
 *   <li>A {@code null} list is written as {@code null}, an empty one as {@code []}.</li>
 *   <li>Unknown fields are ignored, names match whatever their case, and a string never counts as a number or a boolean.
 *       An absent or null {@code String} is read as {@code ""} unless it is {@link Nullable}. An {@code int} takes any
 *       64-bit number ({@link IntegerDeserializer}).</li>
 * </ul>
 */
public final class Json {
    /** Past this a double skips whole numbers. */
    private static final double LARGEST_WHOLE = 1L << 53;

    private Json() {}

    public static final ObjectMapper MAPPER = build();

    private static ObjectMapper build() {
        JsonFactory factory = JsonFactory.builder()
                // encoding/json nests 10000 deep and has no limit on a string or a number.
                .streamReadConstraints(StreamReadConstraints.builder().maxNestingDepth(10000)
                        .maxStringLength(Integer.MAX_VALUE).maxNumberLength(Integer.MAX_VALUE).build())
                .enable(StreamReadFeature.INCLUDE_SOURCE_IN_LOCATION)
                .disable(JsonReadFeature.ALLOW_NON_NUMERIC_NUMBERS)
                .enable(JsonWriteFeature.COMBINE_UNICODE_SURROGATES_IN_UTF8)
                .build();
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

        SimpleModule module = new SimpleModule("traceway");
        module.addSerializer(Instant.class, new InstantSerializer());
        module.addSerializer(OffsetDateTime.class, new OffsetDateTimeSerializer());
        module.addSerializer(Double.class, new DoubleSerializer());
        module.addSerializer(double.class, new DoubleSerializer());
        module.addDeserializer(Instant.class, new InstantDeserializer());
        module.addDeserializer(String.class, new UnicodeStringDeserializer());
        module.addDeserializer(int.class, new IntegerDeserializer<>(int.class));
        module.addDeserializer(Integer.class, new IntegerDeserializer<>(Integer.class));
        module.addDeserializer(long.class, new IntegerDeserializer<>(long.class));
        module.addDeserializer(Long.class, new IntegerDeserializer<>(Long.class));
        module.addDeserializer(double.class, new FiniteDoubleDeserializer(double.class, 0d));
        module.addDeserializer(Double.class, new FiniteDoubleDeserializer(Double.class, null));
        module.addDeserializer(OffsetDateTime.class, new OffsetDateTimeDeserializer());
        module.addDeserializer(UUID.class, new UuidDeserializer());
        mapper.registerModule(module);
        return mapper;
    }

    /** The compact text in UTF-8. */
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

    public static <T> T decode(byte[] data, TypeReference<T> type) throws IOException {
        return MAPPER.readValue(data, type);
    }

    public static JsonNode tree(byte[] data) throws IOException {
        return MAPPER.readTree(data);
    }

    /** An object that keeps the order its fields are set in. */
    public static ObjectNode object() {
        return MAPPER.createObjectNode();
    }

    /** A JSON object of alternating keys and values, which may be null. */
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

    /** {@code {"error": message}}, the body of an error the client is told about. */
    public static Map<String, Object> error(String message) {
        return h("error", message);
    }

    // ---- time ----------------------------------------------------------------------------------------------

    /** RFC 3339 in UTC, without the trailing zeros of the fraction. */
    public static String formatTime(Instant t) {
        return formatTime(t.atOffset(ZoneOffset.UTC));
    }

    /** RFC 3339 without the trailing zeros of the fraction, {@code Z} for a zero offset. */
    public static String formatTime(OffsetDateTime t) {
        if (t.getYear() < 0 || t.getYear() > 9999) {
            throw new IllegalArgumentException("year outside of range [0,9999]");
        }
        return DateTimeFormatter.ISO_OFFSET_DATE_TIME.format(t);
    }

    /** RFC 3339 with an optional fraction. */
    public static OffsetDateTime parseTime(String s) {
        return GoTime.parse(s);
    }

    /** Writes a whole number as an integer: a client that reads one refuses {@code 5.0} and {@code 1.2E7}. */
    public static void writeNumber(JsonGenerator out, double value) throws IOException {
        if (!Double.isFinite(value)) {
            throw new JsonGenerationException("unsupported value: " + value, out);
        }
        if (value == Math.rint(value) && Math.abs(value) < LARGEST_WHOLE) {
            out.writeNumber((long) value);
        } else {
            out.writeNumber(value);
        }
    }

    static final class DoubleSerializer extends JsonSerializer<Double> {
        @Override
        public void serialize(Double value, JsonGenerator gen, SerializerProvider serializers) throws IOException {
            writeNumber(gen, value);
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

    /** Half of a surrogate pair is no character and becomes U+FFFD; UTF-8 could not hold it. */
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

    /** With or without dashes, in braces, or as a urn. */
    static final class UuidDeserializer extends JsonDeserializer<UUID> {
        @Override
        public UUID deserialize(JsonParser p, DeserializationContext ctxt) throws IOException {
            if (p.currentToken() != JsonToken.VALUE_STRING) {
                return (UUID) ctxt.handleUnexpectedToken(UUID.class, p);
            }
            UUID id = Uuids.parse(p.getText());
            if (id == null) {
                throw ctxt.weirdStringException(p.getText(), UUID.class, "invalid UUID");
            }
            return id;
        }
    }
}
