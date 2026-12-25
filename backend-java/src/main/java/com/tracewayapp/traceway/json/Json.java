package com.tracewayapp.traceway.json;

import com.fasterxml.jackson.annotation.JsonAutoDetect;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonSetter;
import com.fasterxml.jackson.annotation.Nulls;
import com.tracewayapp.traceway.util.Uuids;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.UUID;
import java.util.function.Consumer;
import tools.jackson.core.JacksonException;
import tools.jackson.core.JsonGenerator;
import tools.jackson.core.JsonParser;
import tools.jackson.core.JsonToken;
import tools.jackson.core.StreamReadConstraints;
import tools.jackson.core.StreamReadFeature;
import tools.jackson.core.StreamWriteFeature;
import tools.jackson.core.exc.StreamWriteException;
import tools.jackson.core.json.JsonFactory;
import tools.jackson.core.json.JsonWriteFeature;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.DeserializationContext;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JacksonModule;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.MapperFeature;
import tools.jackson.databind.SerializationContext;
import tools.jackson.databind.SerializationFeature;
import tools.jackson.databind.ValueDeserializer;
import tools.jackson.databind.ValueSerializer;
import tools.jackson.databind.cfg.CoercionAction;
import tools.jackson.databind.cfg.CoercionInputShape;
import tools.jackson.databind.cfg.MutableCoercionConfig;
import tools.jackson.databind.deser.jdk.NumberDeserializers;
import tools.jackson.databind.deser.jdk.StringDeserializer;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.module.SimpleModule;
import tools.jackson.databind.node.ObjectNode;
import tools.jackson.databind.type.LogicalType;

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
 *       An absent or null {@code String} is read as {@code ""} unless it is {@link KeepNull}. An {@code int} takes any
 *       64-bit number ({@link IntegerDeserializer}).</li>
 * </ul>
 */
public final class Json {
    /** Past this a double skips whole numbers. */
    private static final double LARGEST_WHOLE = 1L << 53;

    private Json() {}

    public static final JsonMapper MAPPER = build();

    private static JsonMapper build() {
        JsonFactory factory = JsonFactory.builder()
                // Stored documents and payloads of the SDKs have no limit on a string or a number.
                .streamReadConstraints(StreamReadConstraints.builder().maxNestingDepth(10000)
                        .maxStringLength(Integer.MAX_VALUE).maxNumberLength(Integer.MAX_VALUE).build())
                .enable(StreamReadFeature.INCLUDE_SOURCE_IN_LOCATION)
                .enable(JsonWriteFeature.COMBINE_UNICODE_SURROGATES_IN_UTF8)
                .build();
        JsonMapper.Builder builder = JsonMapper.builder(factory)
                .enable(MapperFeature.ACCEPT_CASE_INSENSITIVE_PROPERTIES)
                .disable(MapperFeature.ALLOW_COERCION_OF_SCALARS, MapperFeature.SORT_PROPERTIES_ALPHABETICALLY)
                .disable(DeserializationFeature.ACCEPT_FLOAT_AS_INT, DeserializationFeature.FAIL_ON_NULL_FOR_PRIMITIVES)
                .enable(SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS)
                .disable(StreamWriteFeature.AUTO_CLOSE_TARGET)
                .changeDefaultVisibility(visible -> visible.withFieldVisibility(JsonAutoDetect.Visibility.NONE)
                        .withIsGetterVisibility(JsonAutoDetect.Visibility.NONE))
                .changeDefaultPropertyInclusion(_ -> JsonInclude.Value.ALL_ALWAYS)
                .withConfigOverride(String.class, text -> text.setNullHandling(JsonSetter.Value.forValueNulls(Nulls.AS_EMPTY)))
                .withCoercionConfig(LogicalType.Integer, refuse(CoercionInputShape.String, CoercionInputShape.EmptyString, CoercionInputShape.Float))
                .withCoercionConfig(LogicalType.Textual, refuse(CoercionInputShape.Integer, CoercionInputShape.Float, CoercionInputShape.Boolean));
        for (LogicalType type : List.of(LogicalType.Float, LogicalType.Boolean)) {
            builder.withCoercionConfig(type, refuse(CoercionInputShape.String, CoercionInputShape.EmptyString));
        }
        return builder.addModule(values()).build();
    }

    private static Consumer<MutableCoercionConfig> refuse(CoercionInputShape... shapes) {
        return coercions -> {
            for (CoercionInputShape shape : shapes) {
                coercions.setCoercion(shape, CoercionAction.Fail);
            }
        };
    }

    private static JacksonModule values() {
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
        return module;
    }

    /** The compact text in UTF-8. */
    public static byte[] encode(Object value) {
        try {
            return MAPPER.writeValueAsBytes(value);
        } catch (JacksonException e) {
            throw new IllegalArgumentException("json: " + e.getOriginalMessage(), e);
        }
    }

    public static String encodeString(Object value) {
        return new String(encode(value), StandardCharsets.UTF_8);
    }

    public static <T> T decode(byte[] data, Class<T> type) {
        return MAPPER.readValue(data, type);
    }

    /** Goes through the bytes, because {@link RawJson} cannot be cut out of a longer {@code String}, which Jackson streams. */
    public static <T> T decode(String data, Class<T> type) {
        return decode(data.getBytes(StandardCharsets.UTF_8), type);
    }

    public static <T> T decode(byte[] data, TypeReference<T> type) {
        return MAPPER.readValue(data, type);
    }

    public static JsonNode tree(byte[] data) {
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
        return JsonTimes.parse(s);
    }

    /** Writes a whole number as an integer: a client that reads one refuses {@code 5.0} and {@code 1.2E7}. */
    public static void writeNumber(JsonGenerator out, double value) {
        if (!Double.isFinite(value)) {
            throw new StreamWriteException(out, "unsupported value: " + value);
        }
        if (value == Math.rint(value) && Math.abs(value) < LARGEST_WHOLE) {
            out.writeNumber((long) value);
        } else {
            out.writeNumber(value);
        }
    }

    static final class DoubleSerializer extends ValueSerializer<Double> {
        @Override
        public void serialize(Double value, JsonGenerator gen, SerializationContext serializers) {
            writeNumber(gen, value);
        }
    }

    static final class InstantSerializer extends ValueSerializer<Instant> {
        @Override
        public void serialize(Instant value, JsonGenerator gen, SerializationContext serializers) {
            gen.writeString(formatTime(value));
        }
    }

    static final class OffsetDateTimeSerializer extends ValueSerializer<OffsetDateTime> {
        @Override
        public void serialize(OffsetDateTime value, JsonGenerator gen, SerializationContext serializers) {
            gen.writeString(formatTime(value));
        }
    }

    /** Half of a surrogate pair is no character and becomes U+FFFD; UTF-8 could not hold it. */
    static final class UnicodeStringDeserializer extends StringDeserializer {
        @Override
        public String deserialize(JsonParser p, DeserializationContext ctxt) {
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
        public Double deserialize(JsonParser p, DeserializationContext ctxt) {
            Double value = super.deserialize(p, ctxt);
            if (value != null && value.isInfinite()) {
                throw ctxt.weirdNumberException(value, Double.class, "out of range");
            }
            return value;
        }
    }

    static final class InstantDeserializer extends ValueDeserializer<Instant> {
        @Override
        public Instant deserialize(JsonParser p, DeserializationContext ctxt) {
            if (p.currentToken() != JsonToken.VALUE_STRING) {
                return (Instant) ctxt.handleUnexpectedToken(Instant.class, p);
            }
            try {
                return parseTime(p.getString()).toInstant();
            } catch (IllegalArgumentException e) {
                throw ctxt.weirdStringException(p.getString(), Instant.class, e.getMessage());
            }
        }
    }

    static final class OffsetDateTimeDeserializer extends ValueDeserializer<OffsetDateTime> {
        @Override
        public OffsetDateTime deserialize(JsonParser p, DeserializationContext ctxt) {
            if (p.currentToken() != JsonToken.VALUE_STRING) {
                return (OffsetDateTime) ctxt.handleUnexpectedToken(OffsetDateTime.class, p);
            }
            try {
                return parseTime(p.getString());
            } catch (IllegalArgumentException e) {
                throw ctxt.weirdStringException(p.getString(), OffsetDateTime.class, e.getMessage());
            }
        }
    }

    /** With or without dashes, in braces, or as a urn. */
    static final class UuidDeserializer extends ValueDeserializer<UUID> {
        @Override
        public UUID deserialize(JsonParser p, DeserializationContext ctxt) {
            if (p.currentToken() != JsonToken.VALUE_STRING) {
                return (UUID) ctxt.handleUnexpectedToken(UUID.class, p);
            }
            UUID id = Uuids.parse(p.getString());
            if (id == null) {
                throw ctxt.weirdStringException(p.getString(), UUID.class, "invalid UUID");
            }
            return id;
        }
    }
}
