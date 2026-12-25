package com.tracewayapp.traceway.query.promql.labels;

import com.tracewayapp.traceway.query.text.ByteText;
import com.tracewayapp.traceway.query.text.QueryRegex;

/** One condition of a selector on a label. A regular expression has to match the whole value. */
public final class Matcher {
    public enum Type {
        EQUAL("="), NOT_EQUAL("!="), REGEXP("=~"), NOT_REGEXP("!~");

        public final String symbol;

        Type(String symbol) {
            this.symbol = symbol;
        }
    }

    private final Type type;
    private final String name;
    private final String value;
    private final QueryRegex regex;

    /** Throws {@link QueryRegex.SyntaxException} for an invalid pattern. */
    public Matcher(Type type, String name, String value) {
        this.type = type;
        this.name = name;
        this.value = value;
        this.regex = type == Type.REGEXP || type == Type.NOT_REGEXP ? QueryRegex.anchored(value) : null;
    }

    public static Matcher equal(String name, String value) {
        return new Matcher(Type.EQUAL, name, value);
    }

    public Type type() {
        return type;
    }

    public String name() {
        return name;
    }

    public String value() {
        return value;
    }

    /** The compiled pattern, null for an equality matcher. */
    public QueryRegex regex() {
        return regex;
    }

    public boolean matches(String s) {
        return switch (type) {
            case EQUAL -> s.equals(value);
            case NOT_EQUAL -> !s.equals(value);
            case REGEXP -> regex.matches(s);
            case NOT_REGEXP -> !regex.matches(s);
        };
    }

    @Override
    public boolean equals(Object o) {
        return o instanceof Matcher m && type == m.type && name.equals(m.name) && value.equals(m.value);
    }

    @Override
    public int hashCode() {
        return 31 * (31 * type.hashCode() + name.hashCode()) + value.hashCode();
    }

    @Override
    public String toString() {
        return (Labels.isLegacyName(name) ? name : ByteText.quote(name)) + type.symbol + ByteText.quote(value);
    }
}
