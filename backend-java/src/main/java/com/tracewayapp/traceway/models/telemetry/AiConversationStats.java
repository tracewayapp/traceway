package com.tracewayapp.traceway.models.telemetry;

import java.time.Instant;
import java.util.List;
import org.jspecify.annotations.Nullable;

/** One conversation of a list. The lists of names are null when there are none. */
public record AiConversationStats(String conversationId, String userId, long turns, long totalTokens, double totalCost,
        long toolCallCount, @Nullable List<String> toolNames, @Nullable List<String> models, boolean flagged,
        @Nullable List<String> flaggedTerms, Instant firstSeen, Instant lastSeen) {}
