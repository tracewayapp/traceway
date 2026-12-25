package com.tracewayapp.traceway.models.telemetry;

import java.time.Instant;

/** The conversations of one user added up. */
public record AiUserStats(String userId, long conversationCount, long totalCalls, double avgTurns, long minTurns,
        double medianTurns, double avgCostPerConversation, double totalCost, long flaggedConversationCount, long totalTokens,
        Instant lastSeen) {}
