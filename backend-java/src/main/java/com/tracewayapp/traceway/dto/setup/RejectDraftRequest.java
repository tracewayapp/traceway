package com.tracewayapp.traceway.dto.setup;

import com.fasterxml.jackson.annotation.JsonSetter;

/** Why a member rejects a plan. What is not a text counts as no reason, since the plan is rejected either way. */
public final class RejectDraftRequest {
    private String reason = "";

    @JsonSetter("reason")
    void readReason(Object value) {
        if (value instanceof String text) {
            reason = text;
        }
    }

    public String reason() {
        return reason;
    }
}
