package com.tracewayapp.traceway.mcp.json;

import com.tracewayapp.traceway.json.Nullable;
import com.tracewayapp.traceway.json.OmitEmpty;
import com.tracewayapp.traceway.util.Uuids;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.lang.reflect.RecordComponent;
import java.lang.reflect.Type;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * The JSON fields of a record, with embedded records flattened into it: what its schema lists and what a value is
 * decoded into.
 */
public final class RecordShape {
    /** @param required the schema lists the field as required: Go's tag has no {@code omitempty} */
    public record Field(String name, Type type, boolean nullable, boolean required, String description, GoInt.Width width) {}

    /** A component: a field of its own, or an embedded record ({@code field} null). */
    private record Component(Field field, RecordShape embedded, Class<?> type) {}

    private static final Map<Class<?>, RecordShape> SHAPES = new ConcurrentHashMap<>();

    private static final OffsetDateTime ZERO_TIME = OffsetDateTime.of(1, 1, 1, 0, 0, 0, 0, ZoneOffset.UTC);

    private final Class<?> type;
    private final List<Component> components = new ArrayList<>();
    private final Map<String, Field> fields = new HashMap<>();
    private final List<Field> ordered = new ArrayList<>();
    private final MethodHandle constructor;

    public static RecordShape of(Class<?> type) {
        RecordShape known = SHAPES.get(type);
        if (known == null) {
            known = new RecordShape(type);
            SHAPES.putIfAbsent(type, known);
        }
        return known;
    }

    private RecordShape(Class<?> type) {
        this.type = type;
        boolean input = type.isAnnotationPresent(ToolInput.class);
        for (RecordComponent component : type.getRecordComponents()) {
            if (component.isAnnotationPresent(Embedded.class)) {
                RecordShape embedded = of(component.getType());
                components.add(new Component(null, embedded, component.getType()));
                embedded.ordered.forEach(this::add);
                continue;
            }
            Description description = component.getAnnotation(Description.class);
            GoInt width = component.getAnnotation(GoInt.class);
            Field field = new Field(
                    input ? snakeCase(component.getName()) : component.getName(),
                    component.getGenericType(),
                    component.isAnnotationPresent(Nullable.class),
                    input ? component.isAnnotationPresent(Required.class) : !component.isAnnotationPresent(OmitEmpty.class),
                    description == null ? "" : description.value(),
                    width == null ? GoInt.Width.INT : width.value());
            components.add(new Component(field, null, component.getType()));
            add(field);
        }
        this.constructor = constructor(type);
    }

    private void add(Field field) {
        fields.put(field.name(), field);
        ordered.add(field);
    }

    /** The fields in declaration order. */
    public List<Field> fields() {
        return ordered;
    }

    public Field field(String name) {
        return fields.get(name);
    }

    /** How Go names the type in an error. */
    String goName() {
        GoStruct name = type.getAnnotation(GoStruct.class);
        return name == null ? type.getSimpleName() : name.value();
    }

    /** The record with every field at Go's zero value. */
    public static <T> T zeroValue(Class<T> type) {
        return type.cast(of(type).build(Map.of()));
    }

    /** The record with these field values; a field without one takes Go's zero value, or null when it is a pointer. */
    Object build(Map<String, Object> values) {
        Object[] arguments = new Object[components.size()];
        for (int i = 0; i < arguments.length; i++) {
            Component component = components.get(i);
            if (component.embedded != null) {
                arguments[i] = component.embedded.build(values);
                continue;
            }
            Object value = values.get(component.field.name());
            arguments[i] = value != null || component.field.nullable() ? value : zero(component.type);
        }
        try {
            return constructor.invokeWithArguments(arguments);
        } catch (RuntimeException | Error e) {
            throw e;
        } catch (Throwable e) {
            throw new IllegalStateException("cannot build " + type, e);
        }
    }

    private static Object zero(Class<?> type) {
        if (type == String.class) {
            return "";
        }
        if (type == long.class) {
            return 0L;
        }
        if (type == double.class) {
            return 0d;
        }
        if (type == boolean.class) {
            return false;
        }
        if (type == UUID.class) {
            return Uuids.NIL;
        }
        if (type == OffsetDateTime.class) {
            return ZERO_TIME;
        }
        return type.isRecord() && type != RawJson.class ? of(type).build(Map.of()) : null;
    }

    private static MethodHandle constructor(Class<?> type) {
        Class<?>[] parameters = Arrays.stream(type.getRecordComponents()).map(RecordComponent::getType).toArray(Class<?>[]::new);
        try {
            return MethodHandles.privateLookupIn(type, MethodHandles.lookup())
                    .findConstructor(type, MethodType.methodType(void.class, parameters));
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException("no canonical constructor on " + type, e);
        }
    }

    private static String snakeCase(String name) {
        StringBuilder out = new StringBuilder(name.length() + 4);
        for (char c : name.toCharArray()) {
            if (Character.isUpperCase(c)) {
                out.append('_').append(Character.toLowerCase(c));
            } else {
                out.append(c);
            }
        }
        return out.toString();
    }
}
