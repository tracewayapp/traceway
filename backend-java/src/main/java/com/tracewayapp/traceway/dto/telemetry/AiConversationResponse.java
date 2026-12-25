package com.tracewayapp.traceway.dto.telemetry;

import com.fasterxml.jackson.annotation.JsonUnwrapped;
import com.tracewayapp.traceway.models.telemetry.AiConversationSummary;
import java.util.List;

/** The calls of a conversation, oldest first. */
public record AiConversationResponse(List<Turn> data, AiConversationSummary stats) {

    /** A call with what was sent and answered, empty when that was not stored. */
    public record Turn(@JsonUnwrapped AiTraceResponse call, String input, String output) {}
}
