package com.tracewayapp.traceway.mcp.tools;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;

/** What calling a tool changes, told to clients as the protocol's tool annotations. */
public enum Effect {
    READ(true, null, false),
    /** Undoable, and repeating the call changes nothing more. */
    IDEMPOTENT(false, false, true),
            /** Adds something, or has a further effect each time. */
            ADDITIVE(false, false, false),
            DESTRUCTIVE(false, true, false);

    public record Annotations(
            @JsonInclude(JsonInclude.Include.NON_NULL) Boolean destructiveHint,
            @JsonProperty("idempotentHint") boolean idempotent,
            @JsonProperty("readOnlyHint") boolean readOnly) {}

    final Annotations annotations;

    Effect(boolean readOnly, Boolean destructive, boolean idempotent) {
        this.annotations = new Annotations(destructive, idempotent, readOnly);
    }
}
