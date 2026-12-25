package com.tracewayapp.traceway.repositories.telemetry;

import com.tracewayapp.traceway.models.telemetry.AiConversationStats;
import com.tracewayapp.traceway.models.telemetry.AiConversationThresholds;
import com.tracewayapp.traceway.models.telemetry.AiUserStats;
import com.tracewayapp.traceway.models.telemetry.Page;
import com.tracewayapp.traceway.models.telemetry.search.SortOrder;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.stream.Stream;

/** What the LLM calls of a conversation, and the conversations of a user, add up to. */
public final class AiConversations {
    private AiConversations() {}

    /** One conversation of one user. */
    public record UserConversation(String userId, long turns, double cost, long tokens, boolean flagged, Instant lastSeen) {}

    /** The distinct values of comma-separated lists, sorted; null without any. */
    public static List<String> union(Stream<String> lists) {
        List<String> values = lists.filter(Objects::nonNull).flatMap(list -> Arrays.stream(list.split(",")))
                .filter(value -> !value.isEmpty()).distinct().sorted().toList();
        return values.isEmpty() ? null : values;
    }

    public static AiConversationThresholds thresholds(List<AiConversationStats> stats) {
        return new AiConversationThresholds(
                Percentiles.of(stats.stream().mapToDouble(AiConversationStats::totalCost).sorted().toArray(), 0.95),
                Percentiles.of(stats.stream().mapToDouble(AiConversationStats::turns).sorted().toArray(), 0.95));
    }

    public static List<AiConversationStats> page(List<AiConversationStats> stats, SortOrder order, Page.Request page) {
        Comparator<AiConversationStats> comparator = switch (order.by()) {
            case "turns" -> Comparator.comparingLong(AiConversationStats::turns);
            case "total_cost" -> Comparator.comparingDouble(AiConversationStats::totalCost);
            case "total_tokens" -> Comparator.comparingLong(AiConversationStats::totalTokens);
            case "tool_call_count" -> Comparator.comparingLong(AiConversationStats::toolCallCount);
            case "user_id" -> Comparator.comparing(AiConversationStats::userId);
            case "first_seen" -> Comparator.comparing(AiConversationStats::firstSeen);
            default -> Comparator.comparing(AiConversationStats::lastSeen);
        };
        return Ordering.page(Ordering.largestFirst(stats, comparator, order.ascending()), page);
    }

    public static List<AiUserStats> perUser(List<UserConversation> conversations) {
        Map<String, List<UserConversation>> byUser = new LinkedHashMap<>();
        for (UserConversation conversation : conversations) {
            byUser.computeIfAbsent(conversation.userId(), user -> new ArrayList<>()).add(conversation);
        }
        List<AiUserStats> stats = new ArrayList<>(byUser.size());
        byUser.forEach((user, own) -> stats.add(perUser(user, own)));
        return stats;
    }

    private static AiUserStats perUser(String user, List<UserConversation> conversations) {
        double[] turns = conversations.stream().mapToDouble(UserConversation::turns).sorted().toArray();
        int count = conversations.size();
        long calls = 0;
        // Added up in reading order: a stream's compensated sum would differ from the Go server in the last digit.
        double cost = 0;
        long tokens = 0;
        long flagged = 0;
        Instant lastSeen = conversations.getFirst().lastSeen();
        for (UserConversation conversation : conversations) {
            calls += conversation.turns();
            cost += conversation.cost();
            tokens += conversation.tokens();
            flagged += conversation.flagged() ? 1 : 0;
            lastSeen = conversation.lastSeen().isAfter(lastSeen) ? conversation.lastSeen() : lastSeen;
        }
        return new AiUserStats(user, count, calls, (double) calls / count, (long) turns[0], Percentiles.of(turns, 0.5),
                cost / count, cost, flagged, tokens, lastSeen);
    }

    public static List<AiUserStats> pageUsers(List<AiUserStats> stats, SortOrder order, Page.Request page) {
        Comparator<AiUserStats> comparator = switch (order.by()) {
            case "conversation_count" -> Comparator.comparingLong(AiUserStats::conversationCount);
            case "total_calls" -> Comparator.comparingLong(AiUserStats::totalCalls);
            case "avg_turns" -> Comparator.comparingDouble(AiUserStats::avgTurns);
            case "min_turns" -> Comparator.comparingLong(AiUserStats::minTurns);
            case "median_turns" -> Comparator.comparingDouble(AiUserStats::medianTurns);
            case "avg_conversation_cost" -> Comparator.comparingDouble(AiUserStats::avgCostPerConversation);
            case "flagged_conversation_count" -> Comparator.comparingLong(AiUserStats::flaggedConversationCount);
            case "total_tokens" -> Comparator.comparingLong(AiUserStats::totalTokens);
            case "last_seen" -> Comparator.comparing(AiUserStats::lastSeen);
            default -> Comparator.comparingDouble(AiUserStats::totalCost);
        };
        return Ordering.page(Ordering.largestFirst(stats, comparator, order.ascending()), page);
    }
}
