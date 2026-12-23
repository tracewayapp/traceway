package com.tracewayapp.traceway.queries.promql.parser;

/** What an expression evaluates to. */
public enum ValueType {
    NONE("none", "none"),
    VECTOR("vector", "instant vector"),
    SCALAR("scalar", "scalar"),
    MATRIX("matrix", "range vector"),
    STRING("string", "string");

    private final String text;
    private final String documented;

    ValueType(String text, String documented) {
        this.text = text;
        this.documented = documented;
    }

    /** The name the documentation and error messages use. */
    public String documented() {
        return documented;
    }

    /** The name in the {@code resultType} of an API response. */
    @Override
    public String toString() {
        return text;
    }
}
