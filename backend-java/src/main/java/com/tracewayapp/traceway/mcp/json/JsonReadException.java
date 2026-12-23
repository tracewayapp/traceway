package com.tracewayapp.traceway.mcp.json;

/** A document or value Go's decoder refuses, with the text of Go's error. */
public final class JsonReadException extends Exception {
    public JsonReadException(String message) {
        super(message, null, false, false);
    }
}
