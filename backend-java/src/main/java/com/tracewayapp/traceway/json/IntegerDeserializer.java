package com.tracewayapp.traceway.json;

import tools.jackson.core.JsonParser;
import tools.jackson.core.JsonToken;
import tools.jackson.databind.BeanProperty;
import tools.jackson.databind.DeserializationContext;
import tools.jackson.databind.ValueDeserializer;
import tools.jackson.databind.deser.jdk.NumberDeserializers;

/**
 * Reads a Go {@code int}, which has 64 bits, into an {@code int} or {@code Integer}. A number too large for 32 bits becomes
 * the largest or smallest one: no row has such an id and it is past every limit, so it is answered like Go answers the
 * number itself. A field that is narrower in Go carries {@link IntSize}. Where the number is shown again, use a {@code long}.
 */
final class IntegerDeserializer<T extends Number> extends ValueDeserializer<T> {
    private final Class<T> type;
    private final ValueDeserializer<?> standard;
    private final IntSize.Type size;

    IntegerDeserializer(Class<T> type) {
        this(type, null);
    }

    private IntegerDeserializer(Class<T> type, IntSize.Type size) {
        this.type = type;
        this.standard = NumberDeserializers.find(type);
        this.size = size;
    }

    @Override
    public ValueDeserializer<?> createContextual(DeserializationContext ctxt, BeanProperty property) {
        IntSize declared = property == null ? null : property.getAnnotation(IntSize.class);
        return declared == null ? this : new IntegerDeserializer<>(type, declared.value());
    }

    @Override
    @SuppressWarnings("unchecked")
    public T deserialize(JsonParser p, DeserializationContext ctxt) {
        if (p.currentToken() != JsonToken.VALUE_NUMBER_INT) {
            return (T) standard.deserialize(p, ctxt);
        }
        long value = p.getLongValue();
        if (size != null && !size.holds(value)) {
            throw ctxt.weirdNumberException(value, type, "out of range");
        }
        return type == long.class || type == Long.class ? (T) (Long) value
                : (T) (Integer) Math.clamp(value, Integer.MIN_VALUE, Integer.MAX_VALUE);
    }

    @Override
    @SuppressWarnings("unchecked")
    public T getNullValue(DeserializationContext ctxt) {
        return (T) standard.getNullValue(ctxt);
    }
}
