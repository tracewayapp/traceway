package com.tracewayapp.traceway.http.binding;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.JsonToken;
import com.fasterxml.jackson.databind.JavaType;
import com.fasterxml.jackson.databind.exc.InvalidFormatException;
import com.tracewayapp.traceway.json.GoJson;
import com.tracewayapp.traceway.json.IntSize;
import com.tracewayapp.traceway.json.RawJson;

import java.lang.reflect.RecordComponent;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.UUID;

/** Words the error about a JSON value of the wrong type as Go's decoder does, with the keys as the client wrote them. */
final class TypeErrors {
    /** Where in the target type a value was headed. */
    private record Target(JavaType type, String named) {
        String shownName() {
            return named == null ? goName(type) : named;
        }

        /** What a key or an index of this value leads to; null when the type has no such member. */
        Target child(String segment) {
            if (type.isRecordType()) {
                for (RecordComponent component : type.getRawClass().getRecordComponents()) {
                    if (component.getName().equalsIgnoreCase(segment)) {
                        return new Target(GoJson.MAPPER.constructType(component.getGenericType()), declaredName(component));
                    }
                }
                return null;
            }
            return type.getContentType() == null ? null : new Target(type.getContentType(), null);
        }

        private static String declaredName(RecordComponent component) {
            GoType named = component.getAnnotation(GoType.class);
            IntSize size = component.getAnnotation(IntSize.class);
            return named != null ? named.value() : size != null ? size.value().goName() : null;
        }

        boolean isNumber() {
            Class<?> raw = type.getRawClass();
            return raw == int.class || raw == long.class || raw == double.class || Number.class.isAssignableFrom(raw);
        }
    }

    private TypeErrors() {}

    /** @param parser stands at the value that did not fit */
    static String describe(JsonProcessingException error, JsonParser parser, byte[] body, JavaType root) {
        if (parser.currentToken() == null) {
            return error.getOriginalMessage();
        }
        if (error instanceof InvalidFormatException format && format.getValue() instanceof String text
                && (format.getTargetType() == Instant.class || format.getTargetType() == OffsetDateTime.class)) {
            return timeError(text);
        }
        String[] segments = parser.getParsingContext().pathAsPointer().toString().split("/", -1);
        Target target = new Target(root, null);
        Target parent = target;
        for (int i = 1; i < segments.length && target != null; i++) {
            parent = target;
            target = target.child(unescaped(segments[i]));
        }
        if (target == null) {
            return error.getOriginalMessage();
        }
        String kind = kind(parser.currentToken());
        if (kind.equals("number") && target.isNumber()) {
            kind += " " + numberAt(body, (int) parser.currentTokenLocation().getByteOffset());
        }
        if (segments.length == 1) {
            return "json: cannot unmarshal " + kind + " into Go value of type " + target.shownName();
        }
        StringBuilder path = new StringBuilder(structName(root.getRawClass()));
        for (int i = 1; i < segments.length; i++) {
            path.append('.').append(unescaped(segments[i]));
        }
        String field = parent.type().isCollectionLikeType() ? "" : "Go struct field ";
        return "json: cannot unmarshal " + kind + " into " + field + path + " of type " + target.shownName();
    }

    /** The name of the decoded Go struct without its package. */
    private static String structName(Class<?> type) {
        GoType named = type.getAnnotation(GoType.class);
        return named == null ? type.getSimpleName() : named.value().substring(named.value().lastIndexOf('.') + 1);
    }

    private static String timeError(String text) {
        try {
            GoJson.parseTime(text);
            return "invalid time";
        } catch (IllegalArgumentException e) {
            return e.getMessage();
        }
    }

    private static String unescaped(String segment) {
        return segment.replace("~1", "/").replace("~0", "~");
    }

    private static String kind(JsonToken token) {
        return switch (token) {
            case VALUE_STRING -> "string";
            case VALUE_NUMBER_INT, VALUE_NUMBER_FLOAT -> "number";
            case VALUE_TRUE, VALUE_FALSE -> "bool";
            case START_ARRAY -> "array";
            case START_OBJECT, FIELD_NAME -> "object";
            default -> "value";
        };
    }

    private static String numberAt(byte[] body, int start) {
        int end = start;
        while (end < body.length && "+-.eE0123456789".indexOf(body[end]) >= 0) {
            end++;
        }
        return new String(body, start, end - start, StandardCharsets.US_ASCII);
    }

    private static String goName(JavaType type) {
        Class<?> raw = type.getRawClass();
        if (type.isCollectionLikeType()) {
            return "[]" + goName(type.getContentType());
        }
        if (type.isMapLikeType()) {
            return "map[string]" + goName(type.getContentType());
        }
        if (raw.isAnnotationPresent(GoType.class)) {
            return raw.getAnnotation(GoType.class).value();
        }
        return switch (raw.getSimpleName()) {
            case "String" -> "string";
            case "int", "Integer" -> "int";
            case "long", "Long" -> "int64";
            case "double", "Double" -> "float64";
            case "boolean", "Boolean" -> "bool";
            case "Object" -> "interface {}";
            default -> raw == Instant.class || raw == OffsetDateTime.class ? "time.Time" : raw == UUID.class ? "uuid.UUID"
                    : raw == RawJson.class ? "json.RawMessage" : raw.isRecord() ? "controllers." + raw.getSimpleName() : raw.getSimpleName();
        };
    }
}
