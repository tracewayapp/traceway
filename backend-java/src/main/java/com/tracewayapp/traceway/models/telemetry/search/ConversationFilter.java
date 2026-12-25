package com.tracewayapp.traceway.models.telemetry.search;

/** Empty fields do not narrow. A match on any call keeps the whole conversation. */
public record ConversationFilter(String search, String userId, String model, String toolName, boolean flaggedOnly) {}
