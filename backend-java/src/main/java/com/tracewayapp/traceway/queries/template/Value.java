package com.tracewayapp.traceway.queries.template;

import java.util.Map;

/**
 * A value of a template: a Go type and, by it, a String, a Boolean, a Long for every integer, a Double, a
 * {@link Complex}, a {@link GoMoment}, a {@link GoMoment.Location} or a map.
 */
public record Value(Type type, Object data) {
    /** No value, which prints as {@code <no value>}. */
    public static final Value NIL = new Value(null, null);

    public record Complex(double real, double imaginary) {}

    public static Value of(String s) {
        return new Value(Type.STRING, s);
    }

    public static Value of(boolean b) {
        return new Value(Type.BOOL, b);
    }

    public static Value of(double f) {
        return new Value(Type.FLOAT64, f);
    }

    public static Value of(GoMoment time) {
        return new Value(Type.TIME, time);
    }

    public static Value of(Map<String, String> map) {
        return new Value(Type.MAP, map);
    }

    public static Value ofInt(long n) {
        return new Value(Type.INT, n);
    }

    public static Value ofInt64(long n) {
        return new Value(Type.INT64, n);
    }

    public boolean isNil() {
        return type == null;
    }

    public String string() {
        return (String) data;
    }

    public long integer() {
        return (Long) data;
    }

    public double number() {
        return (Double) data;
    }

    public GoMoment time() {
        return (GoMoment) data;
    }

    @SuppressWarnings("unchecked")
    public Map<String, String> map() {
        return (Map<String, String>) data;
    }

    /** Whether {@code if} takes its first branch. */
    boolean isTrue() {
        return switch (data) {
            case null -> false;
            case Boolean b -> b;
            case String s -> !s.isEmpty();
            case Long n -> n != 0;
            case Double d -> d != 0;
            case Complex c -> c.real != 0 || c.imaginary != 0;
            case Map<?, ?> m -> !m.isEmpty();
            default -> true;
        };
    }
}
