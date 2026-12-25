package com.tracewayapp.traceway.dto.telemetry;

import java.time.Instant;
import org.jspecify.annotations.Nullable;

/** One conversation; either end of the range may be left out. */
public record AiConversationRequest(String conversationId, @Nullable Instant fromDate, @Nullable Instant toDate) {}
