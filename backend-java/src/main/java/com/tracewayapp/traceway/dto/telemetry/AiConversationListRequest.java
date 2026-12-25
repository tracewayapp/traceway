package com.tracewayapp.traceway.dto.telemetry;

import com.fasterxml.jackson.annotation.JsonUnwrapped;
import com.tracewayapp.traceway.models.telemetry.search.ConversationFilter;
import jakarta.validation.Valid;

/** The conversations of a project. A filter keeps the whole conversation when any of its calls matches. */
public record AiConversationListRequest(@Valid @JsonUnwrapped ListRequest list, String userId, String model, String toolName,
        boolean flaggedOnly) {
    public ConversationFilter filter() {
        return new ConversationFilter(list.search(), userId, model, toolName, flaggedOnly);
    }
}
