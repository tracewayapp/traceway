package com.tracewayapp.traceway.sdkconfig.document;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.JsonToken;
import com.tracewayapp.traceway.json.GoJson;
import com.tracewayapp.traceway.json.Nullable;
import com.tracewayapp.traceway.util.GoQuote;

import java.io.IOException;
import java.lang.reflect.ParameterizedType;
import java.lang.reflect.RecordComponent;
import java.lang.reflect.Type;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Go's {@code json.Decoder} with {@code DisallowUnknownFields} over the records of this package. A document is refused with
 * the first problem in document order and Go's words for it, since the dashboard shows them, and a name that comes twice is
 * decoded into what the first one left, as Go does.
 *
 * <p>{@link #decodeReported} reads what clients report instead, where a name this server does not know is skipped.
 */
final class DocumentDecoder {
    private final JsonParser json;
    private final String root;
    private final boolean skipsUnknown;

    private DocumentDecoder(JsonParser json, String root, boolean skipsUnknown) {
        this.json = json;
        this.root = root;
        this.skipsUnknown = skipsUnknown;
    }

    /** @throws InvalidDocumentException with the message of Go's decode error */
    static <T extends Record> T decode(String text, Class<T> type) throws InvalidDocumentException {
        try (JsonParser json = GoJson.MAPPER.getFactory().createParser(text)) {
            DocumentDecoder decoder = new DocumentDecoder(json, type.getSimpleName(), false);
            json.nextToken();
            Object empty = decoder.zero(type);
            return type.cast(json.currentToken() == JsonToken.VALUE_NULL ? empty : decoder.record(type, empty, ""));
        } catch (IOException e) {
            throw new InvalidDocumentException(String.valueOf(e.getMessage()));
        }
    }

    /** Reads one array and nothing after it, like {@code json.Unmarshal}. */
    static <T extends Record> List<T> decodeReported(String text, Class<T> element) throws InvalidDocumentException {
        try (JsonParser json = GoJson.MAPPER.getFactory().createParser(text)) {
            if (json.nextToken() != JsonToken.START_ARRAY) {
                throw new InvalidDocumentException("not an array");
            }
            List<T> items = new DocumentDecoder(json, element.getSimpleName(), true).list(element, element, null, "").stream()
                    .map(element::cast).toList();
            if (json.nextToken() != null) {
                throw new InvalidDocumentException("more than one value");
            }
            return items;
        } catch (IOException e) {
            throw new InvalidDocumentException(String.valueOf(e.getMessage()));
        }
    }

    /** Decodes the current value, which is not null, into a value of the type; {@code old} is what is already there. */
    private Object value(Type type, Object old, String path) throws IOException, InvalidDocumentException {
        if (type instanceof ParameterizedType generic) {
            Type[] arguments = generic.getActualTypeArguments();
            return generic.getRawType() == List.class
                    ? list(type, arguments[0], (List<?>) old, path)
                    : map(type, arguments[1], (Map<?, ?>) old, path);
        }
        Class<?> target = (Class<?>) type;
        if (target == Object.class) {
            return any(path);
        }
        if (target == Mode.class) {
            return new Mode(text(target, path));
        }
        if (target == String.class) {
            return text(target, path);
        }
        if (target.isRecord()) {
            return record(target, old, path);
        }
        if (target == Boolean.class) {
            if (!json.currentToken().isBoolean()) {
                throw mismatch(type, path);
            }
            return json.getBooleanValue();
        }
        return number(target, path);
    }

    private String text(Class<?> target, String path) throws IOException, InvalidDocumentException {
        if (json.currentToken() != JsonToken.VALUE_STRING) {
            throw mismatch(target, path);
        }
        return json.getText();
    }

    private Object number(Class<?> target, String path) throws IOException, InvalidDocumentException {
        if (json.currentToken().isNumeric()) {
            String text = json.getText();
            try {
                if (target == int.class || target == Integer.class) {
                    return Math.toIntExact(Long.parseLong(text));
                }
                if (target == Long.class) {
                    return Long.parseLong(text);
                }
                double number = Double.parseDouble(text);
                if (!Double.isInfinite(number)) {
                    return number;
                }
            } catch (NumberFormatException | ArithmeticException e) {
                // Refused below with the number as it was written.
            }
        }
        throw mismatch(target, path);
    }

    private Object record(Class<?> type, Object old, String path) throws IOException, InvalidDocumentException {
        if (json.currentToken() != JsonToken.START_OBJECT) {
            throw mismatch(type, path);
        }
        RecordComponent[] fields = type.getRecordComponents();
        Object[] values = old == null ? zeros(fields) : read(fields, old);
        while (json.nextToken() != JsonToken.END_OBJECT) {
            String name = json.currentName();
            int field = find(fields, name);
            if (field < 0 && skipsUnknown) {
                json.nextToken();
                json.skipChildren();
                continue;
            }
            if (field < 0) {
                throw new InvalidDocumentException("json: unknown field " + GoQuote.quote(name));
            }
            if (json.nextToken() != JsonToken.VALUE_NULL) {
                values[field] = value(fields[field].getGenericType(), values[field], join(path, name));
            } else if (isPointer(fields[field])) {
                values[field] = null;
            }
        }
        return create(type, fields, values);
    }

    private static int find(RecordComponent[] fields, String name) {
        for (int i = 0; i < fields.length; i++) {
            if (fields[i].getName().equals(name)) {
                return i;
            }
        }
        for (int i = 0; i < fields.length; i++) {
            if (fields[i].getName().equalsIgnoreCase(name)) {
                return i;
            }
        }
        return -1;
    }

    private List<Object> list(Type type, Type element, List<?> old, String path) throws IOException, InvalidDocumentException {
        if (json.currentToken() != JsonToken.START_ARRAY) {
            throw mismatch(type, path);
        }
        List<Object> items = new ArrayList<>();
        while (json.nextToken() != JsonToken.END_ARRAY) {
            int index = items.size();
            Object previous = old != null && index < old.size() ? old.get(index) : zero(element);
            if (json.currentToken() != JsonToken.VALUE_NULL) {
                items.add(value(element, previous, join(path, Integer.toString(index))));
            } else {
                items.add(zero(element) == null ? null : previous);
            }
        }
        return items;
    }

    private Map<String, Object> map(Type type, Type element, Map<?, ?> old, String path)
            throws IOException, InvalidDocumentException {
        if (json.currentToken() != JsonToken.START_OBJECT) {
            throw mismatch(type, path);
        }
        Map<String, Object> entries = new LinkedHashMap<>();
        if (old != null) {
            old.forEach((key, value) -> entries.put((String) key, value));
        }
        while (json.nextToken() != JsonToken.END_OBJECT) {
            String key = json.currentName();
            Object empty = zero(element);
            entries.put(key, json.nextToken() == JsonToken.VALUE_NULL ? empty : value(element, empty, join(path, key)));
        }
        return entries;
    }

    /** What Go's {@code any} holds: a string, a float64, a bool, nil, or lists and maps of them. */
    private Object any(String path) throws IOException, InvalidDocumentException {
        return switch (json.currentToken()) {
            case VALUE_NULL -> null;
            case VALUE_STRING -> json.getText();
            case VALUE_TRUE, VALUE_FALSE -> json.getBooleanValue();
            case START_ARRAY -> {
                List<Object> items = new ArrayList<>();
                while (json.nextToken() != JsonToken.END_ARRAY) {
                    items.add(any(join(path, Integer.toString(items.size()))));
                }
                yield items;
            }
            case START_OBJECT -> {
                Map<String, Object> entries = new LinkedHashMap<>();
                while (json.nextToken() != JsonToken.END_OBJECT) {
                    String key = json.currentName();
                    json.nextToken();
                    entries.put(key, any(join(path, key)));
                }
                yield entries;
            }
            default -> number(double.class, path);
        };
    }

    private InvalidDocumentException mismatch(Type target, String path) throws IOException {
        String found = switch (json.currentToken()) {
            case VALUE_STRING -> "string";
            case VALUE_TRUE, VALUE_FALSE -> "bool";
            case START_ARRAY -> "array";
            case START_OBJECT -> "object";
            default -> isNumber(target) ? "number " + json.getText() : "number";
        };
        String into;
        if (path.isEmpty()) {
            into = "Go value";
        } else if (path.substring(path.lastIndexOf('.') + 1).chars().allMatch(c -> c >= '0' && c <= '9')) {
            into = root + "." + path;
        } else {
            into = "Go struct field " + root + "." + path;
        }
        return new InvalidDocumentException("json: cannot unmarshal " + found + " into " + into + " of type " + goName(target));
    }

    private static boolean isNumber(Type type) {
        return type == int.class || type == double.class || type instanceof Class<?> c && Number.class.isAssignableFrom(c);
    }

    private static String goName(Type type) {
        if (type instanceof ParameterizedType generic) {
            Type[] arguments = generic.getActualTypeArguments();
            Type element = arguments[arguments.length - 1];
            String pointer = isHeldByPointer(element) ? "*" : "";
            return (generic.getRawType() == List.class ? "[]" : "map[string]") + pointer + goName(element);
        }
        Class<?> target = (Class<?>) type;
        if (target == Object.class) {
            return "interface {}";
        }
        if (target.isRecord()) {
            return "sdkconfig." + target.getSimpleName();
        }
        return switch (target.getSimpleName()) {
            case "int", "Integer" -> "int";
            case "Long" -> "int64";
            case "double", "Double" -> "float64";
            case "Boolean" -> "bool";
            default -> "string";
        };
    }

    private static String join(String path, String name) {
        return path.isEmpty() ? name : path + "." + name;
    }

    // ---- records -------------------------------------------------------------------------------------------

    private static boolean isHeldByPointer(Type type) {
        return type instanceof Class<?> c && c.isAnnotationPresent(HeldByPointer.class);
    }

    /** Whether Go's field is a pointer, a slice, a map or an interface, which a JSON null clears; it leaves others alone. */
    private static boolean isPointer(RecordComponent field) {
        return field.getType() == String.class ? field.isAnnotationPresent(Nullable.class) : !field.getType().isPrimitive();
    }

    /** The zero value of a list element or map value. */
    private Object zero(Type type) {
        if (type == String.class) {
            return "";
        }
        if (type == Mode.class) {
            return new Mode("");
        }
        if (type instanceof Class<?> c && c.isRecord() && !isHeldByPointer(c)) {
            RecordComponent[] fields = c.getRecordComponents();
            return create(c, fields, zeros(fields));
        }
        return null;
    }

    private static Object[] zeros(RecordComponent[] fields) {
        return Arrays.stream(fields).map(field -> {
            Class<?> type = field.getType();
            if (type == int.class) {
                return (Object) 0;
            }
            if (type == double.class) {
                return 0.0;
            }
            return isPointer(field) ? null : "";
        }).toArray();
    }

    private static Object[] read(RecordComponent[] fields, Object value) {
        try {
            Object[] values = new Object[fields.length];
            for (int i = 0; i < fields.length; i++) {
                values[i] = fields[i].getAccessor().invoke(value);
            }
            return values;
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException(e);
        }
    }

    private static Object create(Class<?> type, RecordComponent[] fields, Object[] values) {
        try {
            Class<?>[] types = Arrays.stream(fields).map(RecordComponent::getType).toArray(Class<?>[]::new);
            return type.getDeclaredConstructor(types).newInstance(values);
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException(e);
        }
    }
}
