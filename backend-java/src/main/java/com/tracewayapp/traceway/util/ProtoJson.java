package com.tracewayapp.traceway.util;

import com.fasterxml.jackson.core.JsonFactory;
import com.fasterxml.jackson.core.JsonGenerator;
import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.JsonToken;
import com.fasterxml.jackson.core.StreamReadConstraints;
import com.google.protobuf.ByteString;
import com.google.protobuf.Descriptors.Descriptor;
import com.google.protobuf.Descriptors.EnumValueDescriptor;
import com.google.protobuf.Descriptors.FieldDescriptor;
import com.google.protobuf.Descriptors.OneofDescriptor;
import com.google.protobuf.Message;
import com.google.protobuf.MessageOrBuilder;
import com.tracewayapp.traceway.json.GoJson;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.util.Base64;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Go's {@code protojson} for the OTLP messages (no well-known types, maps or extensions): the protobuf JSON mapping
 * with unknown fields discarded on input and default values left out on output.
 */
public final class ProtoJson {
    private static final Set<String> ID_FIELDS = Set.of("trace_id", "span_id", "parent_span_id");
    private static final int MAX_DEPTH = 2000;
    private static final JsonFactory JSON = JsonFactory.builder()
            .streamReadConstraints(StreamReadConstraints.builder()
                    .maxNestingDepth(MAX_DEPTH).maxStringLength(Integer.MAX_VALUE).build())
            .build();

    private ProtoJson() {}

    /** Input that is not the protobuf JSON of the message. */
    public static final class ProtoJsonException extends IOException {
        ProtoJsonException(String message) {
            super(message);
        }
    }

    /**
     * Merges a JSON document into {@code builder}.
     *
     * @param hexIds read trace and span ids as the hex OTLP/JSON uses, not as base64
     */
    public static void merge(byte[] json, Message.Builder builder, boolean hexIds) throws IOException {
        try (JsonParser parser = JSON.createParser(json)) {
            if (parser.nextToken() != JsonToken.START_OBJECT) {
                throw unexpected(parser, "an object");
            }
            readMessage(parser, builder, hexIds);
            if (parser.nextToken() != null) {
                throw unexpected(parser, "the end of the document");
            }
        }
    }

    private static void readMessage(JsonParser parser, Message.Builder builder, boolean hexIds) throws IOException {
        Descriptor type = builder.getDescriptorForType();
        Set<FieldDescriptor> seen = new HashSet<>();
        Set<OneofDescriptor> seenOneofs = new HashSet<>();
        for (JsonToken token = parser.nextToken(); token != JsonToken.END_OBJECT; token = parser.nextToken()) {
            String name = parser.currentName();
            FieldDescriptor field = fieldNamed(type, name);
            token = parser.nextToken();
            if (field == null) {
                parser.skipChildren();
                continue;
            }
            if (!seen.add(field)) {
                throw new ProtoJsonException("duplicate field \"" + name + "\"");
            }
            if (token == JsonToken.VALUE_NULL) {
                continue;
            }
            OneofDescriptor oneof = field.getRealContainingOneof();
            if (oneof != null && !seenOneofs.add(oneof)) {
                throw new ProtoJsonException("error parsing \"" + name + "\", oneof " + oneof.getFullName() + " is already set");
            }
            if (!field.isRepeated()) {
                builder.setField(field, readValue(parser, builder, field, hexIds));
                continue;
            }
            if (token != JsonToken.START_ARRAY) {
                throw unexpected(parser, "an array for " + name);
            }
            while (parser.nextToken() != JsonToken.END_ARRAY) {
                builder.addRepeatedField(field, readValue(parser, builder, field, hexIds));
            }
        }
    }

    private static FieldDescriptor fieldNamed(Descriptor type, String name) {
        FieldDescriptor field = type.findFieldByName(name);
        if (field != null) {
            return field;
        }
        for (FieldDescriptor candidate : type.getFields()) {
            if (candidate.getJsonName().equals(name)) {
                return candidate;
            }
        }
        return null;
    }

    private static Object readValue(JsonParser parser, Message.Builder parent, FieldDescriptor field, boolean hexIds)
            throws IOException {
        JsonToken token = parser.currentToken();
        return switch (field.getJavaType()) {
            case MESSAGE -> {
                if (token != JsonToken.START_OBJECT) {
                    throw unexpected(parser, "an object for " + field.getJsonName());
                }
                Message.Builder child = parent.newBuilderForField(field);
                readMessage(parser, child, hexIds);
                yield child.build();
            }
            case STRING -> {
                if (token != JsonToken.VALUE_STRING) {
                    throw unexpected(parser, "a string for " + field.getJsonName());
                }
                yield parser.getText();
            }
            case BYTE_STRING -> {
                if (token != JsonToken.VALUE_STRING) {
                    throw unexpected(parser, "a string for " + field.getJsonName());
                }
                yield hexIds && ID_FIELDS.contains(field.getName())
                        ? hex(parser.currentName(), parser.getText())
                        : base64(field, parser.getText());
            }
            case BOOLEAN -> {
                if (!token.isBoolean()) {
                    throw unexpected(parser, "a boolean for " + field.getJsonName());
                }
                yield parser.getBooleanValue();
            }
            case INT -> integer(parser, field).intValue();
            case LONG -> integer(parser, field).longValue();
            case DOUBLE -> decimal(parser, field);
            case FLOAT -> (float) decimal(parser, field);
            case ENUM -> enumValue(parser, field);
        };
    }

    private static ByteString hex(String name, String text) throws ProtoJsonException {
        try {
            return ByteString.copyFrom(HexFormat.of().parseHex(text));
        } catch (IllegalArgumentException e) {
            throw new ProtoJsonException("invalid hexadecimal " + name);
        }
    }

    private static ByteString base64(FieldDescriptor field, String text) throws ProtoJsonException {
        boolean urlSafe = text.indexOf('-') >= 0 || text.indexOf('_') >= 0;
        try {
            return ByteString.copyFrom((urlSafe ? Base64.getUrlDecoder() : Base64.getDecoder()).decode(text));
        } catch (IllegalArgumentException e) {
            throw new ProtoJsonException("invalid value for bytes field " + field.getJsonName() + ": " + text);
        }
    }

    private static BigInteger integer(JsonParser parser, FieldDescriptor field) throws IOException {
        String text = numberText(parser, field);
        try {
            BigDecimal value = new BigDecimal(text);
            if (value.scale() < -100 || value.precision() > 100) {
                throw new ArithmeticException();
            }
            BigInteger exact = value.toBigIntegerExact();
            if (inRange(field, exact)) {
                return exact;
            }
        } catch (ArithmeticException | NumberFormatException e) {
            // Reported below like a number out of range.
        }
        throw new ProtoJsonException("invalid value for " + typeName(field) + " field " + field.getJsonName() + ": " + text);
    }

    private static boolean inRange(FieldDescriptor field, BigInteger value) {
        return switch (field.getType()) {
            case UINT32, FIXED32 -> value.signum() >= 0 && value.bitLength() <= 32;
            case UINT64, FIXED64 -> value.signum() >= 0 && value.bitLength() <= 64;
            case INT32, SINT32, SFIXED32 -> value.bitLength() <= 31;
            default -> value.bitLength() <= 63;
        };
    }

    private static String typeName(FieldDescriptor field) {
        return field.getType().name().toLowerCase(java.util.Locale.ROOT);
    }

    /** Numbers may be sent as strings, but only bare ones: no surrounding space, no hexadecimal, no sign prefix. */
    private static String numberText(JsonParser parser, FieldDescriptor field) throws IOException {
        JsonToken token = parser.currentToken();
        if (token.isNumeric()) {
            return parser.getText();
        }
        if (token == JsonToken.VALUE_STRING) {
            String text = parser.getText();
            if (!text.isEmpty() && (text.charAt(0) == '-' || Character.isDigit(text.charAt(0)))) {
                return text;
            }
            throw new ProtoJsonException("invalid value for " + typeName(field) + " field " + field.getJsonName() + ": \"" + text + "\"");
        }
        throw unexpected(parser, "a number for " + field.getJsonName());
    }

    private static double decimal(JsonParser parser, FieldDescriptor field) throws IOException {
        if (parser.currentToken() == JsonToken.VALUE_STRING) {
            switch (parser.getText()) {
                case "NaN" -> {
                    return Double.NaN;
                }
                case "Infinity" -> {
                    return Double.POSITIVE_INFINITY;
                }
                case "-Infinity" -> {
                    return Double.NEGATIVE_INFINITY;
                }
                default -> { }
            }
        }
        String text = numberText(parser, field);
        try {
            double value = Double.parseDouble(text);
            if (!Double.isInfinite(value)) {
                return value;
            }
        } catch (NumberFormatException e) {
            // Reported below like a number out of range.
        }
        throw new ProtoJsonException("invalid value for double field " + field.getJsonName() + ": " + text);
    }

    private static EnumValueDescriptor enumValue(JsonParser parser, FieldDescriptor field) throws IOException {
        if (parser.currentToken() == JsonToken.VALUE_STRING) {
            EnumValueDescriptor value = field.getEnumType().findValueByName(parser.getText());
            if (value == null) {
                throw new ProtoJsonException("invalid value for enum field " + field.getJsonName() + ": \"" + parser.getText() + "\"");
            }
            return value;
        }
        if (!parser.currentToken().isNumeric()) {
            throw unexpected(parser, "an enum value for " + field.getJsonName());
        }
        return field.getEnumType().findValueByNumberCreatingIfUnknown(parser.getIntValue());
    }

    private static ProtoJsonException unexpected(JsonParser parser, String wanted) {
        return new ProtoJsonException("unexpected token " + parser.currentToken() + ", want " + wanted);
    }

    /** The compact JSON of a message. */
    public static byte[] write(MessageOrBuilder message) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try (JsonGenerator generator = GoJson.MAPPER_NO_HTML_ESCAPE.createGenerator(out)) {
            writeMessage(generator, message);
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
        return out.toByteArray();
    }

    private static void writeMessage(JsonGenerator out, MessageOrBuilder message) throws IOException {
        out.writeStartObject();
        for (Map.Entry<FieldDescriptor, Object> entry : message.getAllFields().entrySet()) {
            FieldDescriptor field = entry.getKey();
            out.writeFieldName(field.getJsonName());
            if (!field.isRepeated()) {
                writeValue(out, field, entry.getValue());
                continue;
            }
            out.writeStartArray();
            for (Object value : (List<?>) entry.getValue()) {
                writeValue(out, field, value);
            }
            out.writeEndArray();
        }
        out.writeEndObject();
    }

    private static void writeValue(JsonGenerator out, FieldDescriptor field, Object value) throws IOException {
        switch (field.getJavaType()) {
            case MESSAGE -> writeMessage(out, (Message) value);
            case STRING -> out.writeString((String) value);
            case BYTE_STRING -> out.writeString(Base64.getEncoder().encodeToString(((ByteString) value).toByteArray()));
            case BOOLEAN -> out.writeBoolean((Boolean) value);
            case INT -> out.writeNumber(isUnsigned(field) ? Integer.toUnsignedLong((Integer) value) : (Integer) value);
            case LONG -> out.writeString(isUnsigned(field) ? Long.toUnsignedString((Long) value) : value.toString());
            case DOUBLE, FLOAT -> writeDecimal(out, ((Number) value).doubleValue());
            case ENUM -> {
                EnumValueDescriptor constant = (EnumValueDescriptor) value;
                if (constant.getIndex() == -1) {
                    out.writeNumber(constant.getNumber());
                } else {
                    out.writeString(constant.getName());
                }
            }
        }
    }

    private static boolean isUnsigned(FieldDescriptor field) {
        return switch (field.getType()) {
            case UINT32, FIXED32, UINT64, FIXED64 -> true;
            default -> false;
        };
    }

    private static void writeDecimal(JsonGenerator out, double value) throws IOException {
        if (Double.isNaN(value)) {
            out.writeString("NaN");
        } else if (Double.isInfinite(value)) {
            out.writeString(value > 0 ? "Infinity" : "-Infinity");
        } else {
            out.writeRawValue(GoJson.formatFloat(value));
        }
    }
}
