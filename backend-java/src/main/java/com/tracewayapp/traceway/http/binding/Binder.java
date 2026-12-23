package com.tracewayapp.traceway.http.binding;

import com.fasterxml.jackson.core.JsonParseException;
import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.JsonToken;
import com.fasterxml.jackson.core.io.JsonEOFException;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JavaType;
import com.fasterxml.jackson.databind.ObjectReader;
import com.fasterxml.jackson.databind.exc.MismatchedInputException;
import com.tracewayapp.traceway.json.GoJson;

import java.io.IOException;
import java.lang.annotation.Annotation;
import java.lang.reflect.RecordComponent;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * gin's {@code ShouldBindJSON}: {@code json.NewDecoder(body).Decode} (one value, trailing data ignored) followed by
 * go-playground/validator on the {@code binding} tags, written here as {@link Required}, {@link Email}, {@link Min},
 * {@link Max} and {@link OneOf} on record components. Error messages match Go's, since handlers echo them.
 */
public final class Binder {
    private Binder() {}

    /** A decode or validation failure; {@link #getMessage()} is Go's {@code err.Error()}. */
    public static final class BindException extends Exception {
        public BindException(String message, Throwable cause) {
            super(message, cause);
        }
    }

    private static final ObjectReader BASE = GoJson.MAPPER.reader()
            .without(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);

    public static <T> T bindJson(byte[] body, Class<T> type) throws BindException {
        T value = decode(body, type);
        validate(value);
        return value;
    }

    /** Decodes like {@code json.Decoder.Decode} without validating. */
    public static <T> T decode(byte[] body, Class<T> type) throws BindException {
        return decode(body, GoJson.MAPPER.constructType(type));
    }

    public static <T> T decode(byte[] body, JavaType type) throws BindException {
        int i = 0;
        while (i < body.length && (body[i] == ' ' || body[i] == '\t' || body[i] == '\n' || body[i] == '\r')) {
            i++;
        }
        if (i == body.length) {
            throw new BindException("EOF", null);
        }
        try {
            T value = BASE.forType(type).readValue(body);
            // Go leaves the zero struct when the body is null.
            return value != null || !type.isRecordType() ? value : BASE.forType(type).readValue("{}");
        } catch (JsonEOFException e) {
            throw new BindException("unexpected EOF", e);
        } catch (JsonParseException e) {
            throw new BindException(syntaxMessage(e), e);
        } catch (MismatchedInputException e) {
            throw new BindException(typeMessage(e, type), e);
        } catch (IOException e) {
            String msg = e.getMessage() == null ? "" : e.getMessage();
            if (msg.contains("end-of-input")) {
                throw new BindException("unexpected EOF", e);
            }
            throw new BindException(msg, e);
        }
    }

    private static String syntaxMessage(JsonParseException e) {
        String msg = e.getOriginalMessage();
        if (msg != null && msg.contains("end-of-input")) {
            return "unexpected EOF";
        }
        int idx = msg == null ? -1 : msg.indexOf("character ('");
        if (idx >= 0) {
            int end = msg.indexOf("'", idx + 12);
            if (end > idx) {
                return "invalid character '" + msg.substring(idx + 12, end) + "' looking for beginning of value";
            }
        }
        return "invalid character looking for beginning of value";
    }

    private static String typeMessage(MismatchedInputException e, JavaType root) {
        StringBuilder path = new StringBuilder();
        for (var ref : e.getPath()) {
            if (ref.getFieldName() != null) {
                if (!path.isEmpty()) {
                    path.append('.');
                }
                path.append(ref.getFieldName());
            }
        }
        String jsonType = "value";
        JsonParser p = e.getProcessor() instanceof JsonParser jp ? jp : null;
        if (p != null) {
            JsonToken t = p.currentToken();
            if (t != null) {
                jsonType = switch (t) {
                    case VALUE_STRING -> "string";
                    case VALUE_NUMBER_INT -> "number";
                    case VALUE_NUMBER_FLOAT -> "number";
                    case VALUE_TRUE, VALUE_FALSE -> "bool";
                    case START_ARRAY -> "array";
                    case START_OBJECT -> "object";
                    default -> "value";
                };
            }
        }
        String target = e.getTargetType() == null ? "value" : goTypeName(e.getTargetType());
        if (path.isEmpty()) {
            return "json: cannot unmarshal " + jsonType + " into Go value of type " + target;
        }
        return "json: cannot unmarshal " + jsonType + " into Go struct field " + root.getRawClass().getSimpleName()
                + "." + path + " of type " + target;
    }

    private static String goTypeName(Class<?> c) {
        if (c == String.class) return "string";
        if (c == int.class || c == Integer.class) return "int";
        if (c == long.class || c == Long.class) return "int64";
        if (c == double.class || c == Double.class) return "float64";
        if (c == boolean.class || c == Boolean.class) return "bool";
        if (Collection.class.isAssignableFrom(c)) return "[]string";
        if (Map.class.isAssignableFrom(c)) return "map[string]interface {}";
        return c.getSimpleName();
    }

    // ---- validation ----------------------------------------------------------------------------------------

    private static final Pattern EMAIL = Pattern.compile(
            "^(?:(?:(?:(?:[a-zA-Z]|\\d|[!#\\$%&'\\*\\+\\-\\/=\\?\\^_`{\\|}~]|[\\x{00A0}-\\x{D7FF}\\x{F900}-\\x{FDCF}\\x{FDF0}-\\x{FFEF}])+(?:\\.([a-zA-Z]|\\d|[!#\\$%&'\\*\\+\\-\\/=\\?\\^_`{\\|}~]|[\\x{00A0}-\\x{D7FF}\\x{F900}-\\x{FDCF}\\x{FDF0}-\\x{FFEF}])+)*)|(?:(?:\\x22)(?:(?:(?:(?:\\x20|\\x09)*(?:\\x0d\\x0a))?(?:\\x20|\\x09)+)?(?:(?:[\\x01-\\x08\\x0b\\x0c\\x0e-\\x1f\\x7f]|\\x21|[\\x23-\\x5b]|[\\x5d-\\x7e]|[\\x{00A0}-\\x{D7FF}\\x{F900}-\\x{FDCF}\\x{FDF0}-\\x{FFEF}])|(?:(?:[\\x01-\\x09\\x0b\\x0c\\x0d-\\x7f]|[\\x{00A0}-\\x{D7FF}\\x{F900}-\\x{FDCF}\\x{FDF0}-\\x{FFEF}]))))*(?:(?:(?:\\x20|\\x09)*(?:\\x0d\\x0a))?(\\x20|\\x09)+)?(?:\\x22))))@(?:(?:(?:[a-zA-Z]|\\d|[\\x{00A0}-\\x{D7FF}\\x{F900}-\\x{FDCF}\\x{FDF0}-\\x{FFEF}])|(?:(?:[a-zA-Z]|\\d|[\\x{00A0}-\\x{D7FF}\\x{F900}-\\x{FDCF}\\x{FDF0}-\\x{FFEF}])(?:[a-zA-Z]|\\d|-|\\.|~|[\\x{00A0}-\\x{D7FF}\\x{F900}-\\x{FDCF}\\x{FDF0}-\\x{FFEF}])*(?:[a-zA-Z]|\\d|[\\x{00A0}-\\x{D7FF}\\x{F900}-\\x{FDCF}\\x{FDF0}-\\x{FFEF}])))\\.)+(?:(?:[a-zA-Z]|[\\x{00A0}-\\x{D7FF}\\x{F900}-\\x{FDCF}\\x{FDF0}-\\x{FFEF}])|(?:(?:[a-zA-Z]|[\\x{00A0}-\\x{D7FF}\\x{F900}-\\x{FDCF}\\x{FDF0}-\\x{FFEF}])(?:[a-zA-Z]|\\d|-|\\.|~|[\\x{00A0}-\\x{D7FF}\\x{F900}-\\x{FDCF}\\x{FDF0}-\\x{FFEF}])*(?:[a-zA-Z]|[\\x{00A0}-\\x{D7FF}\\x{F900}-\\x{FDCF}\\x{FDF0}-\\x{FFEF}])))\\.?$");

    public static boolean isEmail(String s) {
        return EMAIL.matcher(s).matches();
    }

    /** go-playground/validator over a record's annotated components; throws with Go's joined message. */
    public static void validate(Object value) throws BindException {
        if (value == null || !value.getClass().isRecord()) {
            return;
        }
        List<String> errors = new ArrayList<>();
        validateRecord(value, value.getClass().getSimpleName(), errors);
        if (!errors.isEmpty()) {
            throw new BindException(String.join("\n", errors), null);
        }
    }

    private static void validateRecord(Object value, String prefix, List<String> errors) {
        for (RecordComponent rc : value.getClass().getRecordComponents()) {
            Object field;
            try {
                rc.getAccessor().setAccessible(true);
                field = rc.getAccessor().invoke(value);
            } catch (ReflectiveOperationException e) {
                throw new IllegalStateException(e);
            }
            String goName = Character.toUpperCase(rc.getName().charAt(0)) + rc.getName().substring(1);
            for (Annotation a : rc.getAnnotations()) {
                String failed = check(a, field);
                if (failed != null) {
                    errors.add("Key: '" + prefix + "." + goName + "' Error:Field validation for '" + goName
                            + "' failed on the '" + failed + "' tag");
                    break;
                }
            }
            if (field != null && field.getClass().isRecord()) {
                validateRecord(field, prefix + "." + goName, errors);
            }
        }
    }

    private static String check(Annotation a, Object field) {
        return switch (a) {
            case Required r -> hasValue(field) ? null : "required";
            case Email e -> field == null || (field instanceof String s && isEmail(s)) ? null : "email";
            case Min m -> field == null || measure(field) >= m.value() ? null : "min";
            case Max m -> field == null || measure(field) <= m.value() ? null : "max";
            case OneOf o -> field == null || List.of(o.value()).contains(String.valueOf(field)) ? null : "oneof";
            default -> null;
        };
    }

    private static boolean hasValue(Object field) {
        return switch (field) {
            case null -> false;
            case String s -> !s.isEmpty();
            case Number n -> n.doubleValue() != 0;
            case Boolean b -> b;
            default -> true;
        };
    }

    private static double measure(Object field) {
        return switch (field) {
            case String s -> s.codePointCount(0, s.length());
            case Number n -> n.doubleValue();
            case Collection<?> c -> c.size();
            case Map<?, ?> m -> m.size();
            default -> 0;
        };
    }
}
