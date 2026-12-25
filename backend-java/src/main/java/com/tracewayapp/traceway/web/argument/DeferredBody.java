package com.tracewayapp.traceway.web.argument;

import com.tracewayapp.traceway.validation.RequestValidator;
import com.tracewayapp.traceway.web.error.ApiExceptionHandler;
import com.tracewayapp.traceway.web.json.ApiJsonConverter;
import java.lang.reflect.Type;
import java.util.function.Supplier;
import tools.jackson.core.JacksonException;

/**
 * The JSON of a request, for a handler that has to tell something else first: an edit of what does not exist answers 404
 * even when its body cannot be read. {@link #get} does what {@code @Valid @RequestBody} does before the handler runs.
 */
public final class DeferredBody<T extends Record> implements Supplier<T> {
    private final byte[] json;
    private final Type type;
    private final RequestValidator validator;

    DeferredBody(byte[] json, Type type, RequestValidator validator) {
        this.json = json;
        this.type = type;
        this.validator = validator;
    }

    public boolean isEmpty() {
        return json.length == 0;
    }

    /** Refuses a body that is missing, cannot be read or breaks a rule. */
    @Override
    @SuppressWarnings("unchecked")
    public T get() {
        T request;
        try {
            request = (T) ApiJsonConverter.parse(json, type);
        } catch (JacksonException e) {
            throw ApiExceptionHandler.refusal(e);
        }
        validator.check(request);
        return request;
    }
}
