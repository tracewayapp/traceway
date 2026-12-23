package com.tracewayapp.traceway.mcp.json;

import com.fasterxml.jackson.annotation.JsonRawValue;
import com.fasterxml.jackson.annotation.JsonValue;

/** A number that keeps its spelling (Go's {@code json.Number}). */
public record JsonNumber(@JsonRawValue @JsonValue String literal) {
    public double value() {
        return Double.parseDouble(literal);
    }

    @Override
    public String toString() {
        return literal;
    }
}
