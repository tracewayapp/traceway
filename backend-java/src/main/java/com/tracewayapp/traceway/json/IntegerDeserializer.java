package com.tracewayapp.traceway.json;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.JsonToken;
import com.fasterxml.jackson.databind.BeanProperty;
import com.fasterxml.jackson.databind.DeserializationContext;
import com.fasterxml.jackson.databind.JsonDeserializer;
import com.fasterxml.jackson.databind.JsonMappingException;
import com.fasterxml.jackson.databind.deser.ContextualDeserializer;
import com.fasterxml.jackson.databind.deser.std.NumberDeserializers;

import java.io.IOException;

/**
 * Reads a Go {@code int}, which has 64 bits, into an {@code int} or {@code Integer}. A number too large for 32 bits becomes
 * the largest or smallest one: no row has such an id and it is past every limit, so it is answered like Go answers the
 * number itself. A field that is narrower in Go carries {@link IntSize}. Where the number is shown again, use a {@code long}.
 */
final class IntegerDeserializer<T extends Number> extends JsonDeserializer<T> implements ContextualDeserializer {
    private final Class<T> type;
    private final JsonDeserializer<?> standard;
    private final IntSize.Type size;

    IntegerDeserializer(Class<T> type) {
        this(type, null);
    }

    private IntegerDeserializer(Class<T> type, IntSize.Type size) {
        this.type = type;
        this.standard = NumberDeserializers.find(type, type.getName());
        this.size = size;
    }

    @Override
    public JsonDeserializer<?> createContextual(DeserializationContext ctxt, BeanProperty property) {
        IntSize declared = property == null ? null : property.getAnnotation(IntSize.class);
        return declared == null ? this : new IntegerDeserializer<>(type, declared.value());
    }

    @Override
    @SuppressWarnings("unchecked")
    public T deserialize(JsonParser p, DeserializationContext ctxt) throws IOException {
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
    public T getNullValue(DeserializationContext ctxt) throws JsonMappingException {
        return (T) standard.getNullValue(ctxt);
    }
}
