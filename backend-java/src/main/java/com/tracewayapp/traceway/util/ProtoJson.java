package com.tracewayapp.traceway.util;

import com.fasterxml.jackson.core.JsonGenerator;
import com.google.protobuf.ByteString;
import com.google.protobuf.Descriptors.Descriptor;
import com.google.protobuf.Descriptors.EnumValueDescriptor;
import com.google.protobuf.Descriptors.FieldDescriptor;
import com.google.protobuf.Descriptors.OneofDescriptor;
import com.google.protobuf.Message;
import com.google.protobuf.MessageOrBuilder;
import com.tracewayapp.traceway.json.GoJson;
import com.tracewayapp.traceway.util.ProtoJsonReader.Kind;
import com.tracewayapp.traceway.util.ProtoJsonReader.Token;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.util.Base64;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Go's {@code protojson} for the OTLP messages (no well-known types, maps or extensions): the protobuf JSON mapping
 * with unknown fields discarded on input and default values left out on output.
 */
public final class ProtoJson {
    private static final Set<String> ID_FIELDS = Set.of("trace_id", "span_id", "parent_span_id");
    private static final int MAX_DEPTH = 10_000;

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
        ProtoJsonReader in = new ProtoJsonReader(json);
        readMessage(in, builder, hexIds, MAX_DEPTH);
        Token end = in.read();
        if (end.kind() != Kind.END) {
            throw in.unexpected(end);
        }
    }

    private static void readMessage(ProtoJsonReader in, Message.Builder builder, boolean hexIds, int depthLeft) throws IOException {
        if (depthLeft == 0) {
            throw tooDeep();
        }
        Token open = in.read();
        if (open.kind() != Kind.OBJECT_OPEN) {
            throw in.unexpected(open);
        }
        Descriptor type = builder.getDescriptorForType();
        Set<FieldDescriptor> seen = new HashSet<>();
        Set<OneofDescriptor> seenOneofs = new HashSet<>();
        for (Token name = in.read(); name.kind() != Kind.OBJECT_CLOSE; name = in.read()) {
            if (name.kind() != Kind.NAME) {
                throw in.unexpected(name);
            }
            FieldDescriptor field = fieldNamed(type, name.text());
            if (field == null) {
                in.skipValue();
                continue;
            }
            if (!seen.add(field)) {
                throw in.invalid(name, "duplicate field " + in.raw(name));
            }
            if (in.peek().kind() == Kind.NULL) {
                in.read();
                continue;
            }
            if (field.isRepeated()) {
                readList(in, builder, field, hexIds, depthLeft);
                continue;
            }
            OneofDescriptor oneof = field.getRealContainingOneof();
            if (oneof != null && !seenOneofs.add(oneof)) {
                throw in.invalid(name, "error parsing " + in.raw(name) + ", oneof " + oneof.getFullName() + " is already set");
            }
            Object value = readValue(in, builder, field, hexIds, depthLeft);
            if (value != null) {
                builder.setField(field, value);
            }
        }
    }

    private static void readList(ProtoJsonReader in, Message.Builder builder, FieldDescriptor field, boolean hexIds, int depthLeft)
            throws IOException {
        Token open = in.read();
        if (open.kind() != Kind.ARRAY_OPEN) {
            throw in.unexpected(open);
        }
        while (in.peek().kind() != Kind.ARRAY_CLOSE) {
            Object value = readValue(in, builder, field, hexIds, depthLeft);
            if (value != null) {
                builder.addRepeatedField(field, value);
            }
        }
        in.read();
    }

    private static ProtoJsonException tooDeep() {
        return new ProtoJsonException("proto: exceeded max recursion depth");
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

    /** Null for the name of an enum value this version does not know, which leaves the field unset. */
    private static Object readValue(ProtoJsonReader in, Message.Builder parent, FieldDescriptor field, boolean hexIds, int depthLeft)
            throws IOException {
        if (field.getJavaType() == FieldDescriptor.JavaType.MESSAGE) {
            Message.Builder child = parent.newBuilderForField(field);
            readMessage(in, child, hexIds, depthLeft - 1);
            return child.build();
        }
        Token token = in.read();
        if (field.getJavaType() == FieldDescriptor.JavaType.ENUM && token.kind() == Kind.STRING) {
            return field.getEnumType().findValueByName(token.text());
        }
        Object value = switch (field.getJavaType()) {
            case STRING -> token.kind() == Kind.STRING ? token.text() : null;
            case BYTE_STRING -> token.kind() == Kind.STRING ? bytes(field, token.text(), hexIds) : null;
            case BOOLEAN -> token.kind() == Kind.BOOL ? (Object) in.raw(token).equals("true") : null;
            case INT -> {
                BigInteger number = integer(in, token, field);
                yield number == null ? null : (Object) number.intValue();
            }
            case LONG -> {
                BigInteger number = integer(in, token, field);
                yield number == null ? null : (Object) number.longValue();
            }
            case DOUBLE -> decimal(in, token);
            case FLOAT -> {
                Double number = decimal(in, token);
                yield number == null ? null : (Object) number.floatValue();
            }
            case ENUM -> {
                BigInteger number = token.kind() == Kind.NUMBER ? integer(in, token, field) : null;
                yield number == null ? null : field.getEnumType().findValueByNumberCreatingIfUnknown(number.intValue());
            }
            case MESSAGE -> throw new IllegalStateException();
        };
        if (value == null) {
            throw in.invalid(token, "invalid value for " + field.getType().name().toLowerCase(Locale.ROOT) + " field "
                    + field.getJsonName() + ": " + in.raw(token));
        }
        return value;
    }

    private static ByteString bytes(FieldDescriptor field, String text, boolean hexIds) {
        try {
            if (hexIds && ID_FIELDS.contains(field.getName())) {
                return ByteString.copyFrom(HexFormat.of().parseHex(text));
            }
            boolean urlSafe = text.indexOf('-') >= 0 || text.indexOf('_') >= 0;
            return ByteString.copyFrom((urlSafe ? Base64.getUrlDecoder() : Base64.getDecoder()).decode(text));
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    /** Numbers may be sent as strings, but only bare ones: no surrounding space, no hexadecimal, no plus sign. */
    private static String numberText(ProtoJsonReader in, Token token) {
        return switch (token.kind()) {
            case NUMBER -> in.raw(token);
            case STRING -> ProtoJsonReader.isNumber(token.text()) ? token.text() : null;
            default -> null;
        };
    }

    /** Null when the token is no whole number in the field's range. */
    private static BigInteger integer(ProtoJsonReader in, Token token, FieldDescriptor field) {
        String text = numberText(in, token);
        if (text == null) {
            return null;
        }
        try {
            BigDecimal value = new BigDecimal(text);
            if (value.scale() < -100 || value.precision() > 100) {
                return null;
            }
            BigInteger exact = value.toBigIntegerExact();
            return inRange(field, exact) ? exact : null;
        } catch (ArithmeticException | NumberFormatException e) {
            return null;
        }
    }

    private static boolean inRange(FieldDescriptor field, BigInteger value) {
        return switch (field.getType()) {
            case UINT32, FIXED32 -> value.signum() >= 0 && value.bitLength() <= 32;
            case UINT64, FIXED64 -> value.signum() >= 0 && value.bitLength() <= 64;
            case INT32, SINT32, SFIXED32, ENUM -> value.bitLength() <= 31;
            default -> value.bitLength() <= 63;
        };
    }

    private static Double decimal(ProtoJsonReader in, Token token) {
        if (token.kind() == Kind.STRING) {
            switch (token.text()) {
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
        String text = numberText(in, token);
        double value = text == null ? Double.NaN : Double.parseDouble(text);
        return Double.isNaN(value) || Double.isInfinite(value) ? null : (Double) value;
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
