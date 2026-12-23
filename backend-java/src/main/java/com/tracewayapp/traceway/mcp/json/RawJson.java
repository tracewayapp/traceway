package com.tracewayapp.traceway.mcp.json;

import com.fasterxml.jackson.annotation.JsonRawValue;
import com.fasterxml.jackson.annotation.JsonValue;

import java.nio.charset.StandardCharsets;

/** A value kept as the bytes it was sent as (Go's {@code json.RawMessage}). */
public record RawJson(byte[] bytes) {
    @JsonValue
    @JsonRawValue
    public String text() {
        return new String(bytes, StandardCharsets.UTF_8);
    }

    public boolean isNull() {
        return bytes.length == 4 && bytes[0] == 'n';
    }
}
