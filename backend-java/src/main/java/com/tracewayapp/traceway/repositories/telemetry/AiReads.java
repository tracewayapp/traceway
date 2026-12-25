package com.tracewayapp.traceway.repositories.telemetry;

import com.tracewayapp.traceway.models.telemetry.AiConversationStats;
import com.tracewayapp.traceway.models.telemetry.AiConversationThresholds;
import com.tracewayapp.traceway.models.telemetry.AiTrace;
import com.tracewayapp.traceway.models.telemetry.AiTraceStats;
import com.tracewayapp.traceway.models.telemetry.AiTraceSummary;
import com.tracewayapp.traceway.models.telemetry.AiUserStats;
import com.tracewayapp.traceway.models.telemetry.Page;
import com.tracewayapp.traceway.models.telemetry.search.ConversationFilter;
import com.tracewayapp.traceway.models.telemetry.search.NameFilter;
import com.tracewayapp.traceway.models.telemetry.search.SortOrder;
import com.tracewayapp.traceway.models.telemetry.search.Window;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/** The reads over ai_traces_v2. */
public interface AiReads {

    record Conversations(Page<AiConversationStats> page, AiConversationThresholds thresholds) {}

    Page<AiTraceStats> grouped(Window window, NameFilter filter, Page.Request page, SortOrder order);

    Page<AiTrace> ofTraceName(Window window, String traceName, Page.Request page, SortOrder order);

    AiTraceSummary stats(Window window, String traceName);

    /** Looks within a day of {@code recordedAt}, or everywhere when it is null. */
    Optional<AiTrace> find(UUID projectId, UUID id, Instant recordedAt);

    /** The calls that belong to a trace, in any of the projects, oldest first. */
    List<AiTrace> ofTrace(String traceId, List<UUID> projectIds, Instant recordedAt);

    Conversations conversations(Window window, ConversationFilter filter, Page.Request page, SortOrder order);

    /** The calls of a conversation, oldest first, at most 1000. Either end of the range may be null. */
    List<AiTrace> ofConversation(UUID projectId, String conversationId, Instant from, Instant to);

    Page<AiUserStats> users(Window window, String search, Page.Request page, SortOrder order);

    List<String> models(Window window);

    /** The tools called, null when none were. */
    List<String> toolNames(Window window);
}
