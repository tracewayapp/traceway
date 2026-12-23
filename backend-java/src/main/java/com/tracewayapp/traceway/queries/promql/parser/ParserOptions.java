package com.tracewayapp.traceway.queries.promql.parser;

/** The experimental parts of PromQL. Queries run with {@link #DEFAULT}; the rest exists for Prometheus' own tests. */
public record ParserOptions(boolean experimentalFunctions, boolean fillModifiers, boolean unquotedUtf8Names) {
    public static final ParserOptions DEFAULT = new ParserOptions(false, false, false);
    public static final ParserOptions ALL = new ParserOptions(true, true, false);
}
