package com.tracewayapp.traceway.dto.telemetry;

import java.util.List;

/** What a filter editor offers while its user types. */
public record SuggestionsResponse(List<String> suggestions) {}
