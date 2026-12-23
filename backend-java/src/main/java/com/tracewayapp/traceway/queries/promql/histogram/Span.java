package com.tracewayapp.traceway.queries.promql.histogram;

/** A run of consecutive buckets: {@code offset} buckets after the end of the previous span, {@code length} long. */
public record Span(int offset, int length) {
    static final Span[] NONE = new Span[0];
}
