package com.tracewayapp.traceway.models.telemetry;

import java.time.Instant;
import java.util.List;

/** One conversation of a list. */
public record AiConversationStats(String conversationId, String userId, long turns, long totalTokens, double totalCost,
        long toolCallCount, List<String> toolNames, List<String> models, boolean flagged,
        List<String> flaggedTerms, Instant firstSeen, Instant lastSeen) {}
