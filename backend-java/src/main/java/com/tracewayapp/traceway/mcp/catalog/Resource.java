package com.tracewayapp.traceway.mcp.catalog;

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.tracewayapp.traceway.json.OmitEmpty;

import java.nio.charset.StandardCharsets;

/** A text a client can read by its URI; its JSON is the entry of {@code resources/list}. */
public record Resource(@OmitEmpty String description, String mimeType, String name, int size, String uri,
        @JsonIgnore String text) {

    static Resource markdown(String uri, String name, String description, String text) {
        return new Resource(description, "text/markdown", name, text.getBytes(StandardCharsets.UTF_8).length, uri, text);
    }
}
