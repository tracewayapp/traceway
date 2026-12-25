package com.tracewayapp.traceway.models.telemetry.search;

/** The built-in fields of a span that a search can be narrowed by. */
public enum SpanField implements SearchField {
    SERVICE("serviceName", "service_name", true),
    TRACE("traceId", "trace_id", false),
    KIND("kind", "span_kind", false),
    STATUS("status", "status_code", false);

    private final String key;
    private final String column;
    private final boolean takesSubstring;

    SpanField(String key, String column, boolean takesSubstring) {
        this.key = key;
        this.column = column;
        this.takesSubstring = takesSubstring;
    }

    @Override
    public String key() {
        return key;
    }

    @Override
    public String column() {
        return column;
    }

    @Override
    public boolean takesSubstring() {
        return takesSubstring;
    }
}
