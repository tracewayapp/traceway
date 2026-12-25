package com.tracewayapp.traceway.models.telemetry.search;

/** The built-in fields of a log that a search can be narrowed by. */
public enum LogField implements SearchField {
    SERVICE("serviceName", "service_name", true),
    SCOPE("scopeName", "scope_name", true),
    TRACE("traceId", "trace_id", false),
    SPAN("spanId", "span_id", false),
    BODY("body", "body", false);

    private final String key;
    private final String column;
    private final boolean takesSubstring;

    LogField(String key, String column, boolean takesSubstring) {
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
