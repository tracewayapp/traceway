package com.tracewayapp.traceway.queries.template;

import java.util.List;

/**
 * A function a template can call.
 *
 * @param parameters the types of the fixed parameters
 * @param rest the type of any further arguments, null when there are none
 */
public record Function(String name, List<Type> parameters, Type rest, Body body) {
    /** Throws {@link TemplateException} for what Go returns as the function's error. */
    @FunctionalInterface
    public interface Body {
        Value call(List<Value> arguments);
    }

    public static Function of(String name, Body body, Type... parameters) {
        return new Function(name, List.of(parameters), null, body);
    }

    public static Function variadic(String name, Body body, Type rest, Type... parameters) {
        return new Function(name, List.of(parameters), rest, body);
    }
}
