package com.tracewayapp.traceway.models.notifications;

import java.util.List;

/** What the AI rules read of a stored call. */
public record ReportedAiTrace(String traceName, double totalCost, String conversationId, String userId, boolean flagged,
        List<String> flaggedTerms) {}
