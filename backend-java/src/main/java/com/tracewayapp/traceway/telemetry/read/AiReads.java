package com.tracewayapp.traceway.telemetry.read;

import com.tracewayapp.traceway.db.Repositories;
import com.tracewayapp.traceway.telemetry.model.AiTrace;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/** The reads over ai_traces_v2. */
public interface AiReads {
    static AiReads get() {
        return Repositories.get(AiReads.class);
    }

    /** The calls of one trace name; durations in nanoseconds. */
    record Stats(String traceName, long count, long p50Duration, long p95Duration, long avgDuration, long totalTokens,
                 double totalCost, double avgInputTokens, double avgOutputTokens, Instant lastSeen, boolean hasRoot,
                 boolean hasNonRoot) {}

    /** Durations in milliseconds, throughput per minute. */
    record DetailStats(long count, double avgDuration, double medianDuration, double p95Duration, long totalTokens,
                       double totalCost, double avgInputTokens, double avgOutputTokens, double throughput) {}

    /** Empty fields do not narrow. A match on any call keeps the whole conversation. */
    record ConversationFilter(String search, String userId, String model, String toolName, boolean flaggedOnly) {}

    record Conversations(Page<AiConversations.Stats> page, AiConversations.Thresholds thresholds) {}

    Page<Stats> grouped(Window window, NameFilter filter, Page.Request page, SortOrder order);

    Page<AiTrace> ofTraceName(Window window, String traceName, Page.Request page, SortOrder order);

    DetailStats stats(Window window, String traceName);

    /** Looks within a day of {@code recordedAt}, or everywhere when it is null. */
    Optional<AiTrace> find(UUID projectId, UUID id, Instant recordedAt);

    /** The calls that belong to a trace, in any of the projects, oldest first. */
    List<AiTrace> ofTrace(String traceId, List<UUID> projectIds, Instant recordedAt);

    Conversations conversations(Window window, ConversationFilter filter, Page.Request page, SortOrder order);

    /** The calls of a conversation, oldest first, at most 1000. Either end of the range may be null. */
    List<AiTrace> ofConversation(UUID projectId, String conversationId, Instant from, Instant to);

    Page<AiConversations.UserStats> users(Window window, String search, Page.Request page, SortOrder order);

    List<String> models(Window window);

    /** The tools called, null when none were. */
    List<String> toolNames(Window window);
}
