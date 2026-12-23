package com.tracewayapp.traceway.telemetry.read;

import com.tracewayapp.traceway.telemetry.model.AiTrace;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.stream.Stream;

/** What the LLM calls of a conversation, and the conversations of a user, add up to ({@code shared/ai_conversations.go}). */
public final class AiConversations {
    private AiConversations() {}

    public record Stats(String conversationId, String userId, long turns, long totalTokens, double totalCost, long toolCallCount,
                        List<String> toolNames, List<String> models, boolean flagged, List<String> flaggedTerms, Instant firstSeen,
                        Instant lastSeen) {}

    /** Above these a conversation stands out: the 95th percentiles over every conversation of the range. */
    public record Thresholds(double p95Cost, double p95Turns) {}

    /** {@code avgDuration} is in milliseconds. */
    public record DetailStats(long turns, long totalTokens, double totalCost, long toolCallCount, double avgDuration,
                              List<String> models, boolean flagged, List<String> flaggedTerms, String userId,
                              Instant firstSeen, Instant lastSeen) {}

    public record UserStats(String userId, long conversationCount, long totalCalls, double avgTurns, long minTurns,
                            double medianTurns, double avgCostPerConversation, double totalCost, long flaggedConversationCount,
                            long totalTokens, Instant lastSeen) {}

    /** One conversation of one user. */
    record UserConversation(String userId, long turns, double cost, long tokens, boolean flagged, Instant lastSeen) {}

    /** The distinct values of comma-separated lists, sorted; null without any. */
    static List<String> union(Stream<String> lists) {
        List<String> values = lists.filter(Objects::nonNull).flatMap(list -> Arrays.stream(list.split(",")))
                .filter(value -> !value.isEmpty()).distinct().sorted().toList();
        return values.isEmpty() ? null : values;
    }

    static Thresholds thresholds(List<Stats> stats) {
        return new Thresholds(Percentiles.of(stats.stream().mapToDouble(Stats::totalCost).sorted().toArray(), 0.95),
                Percentiles.of(stats.stream().mapToDouble(Stats::turns).sorted().toArray(), 0.95));
    }

    static List<Stats> page(List<Stats> stats, SortOrder order, Page.Request page) {
        Comparator<Stats> comparator = switch (order.by()) {
            case "turns" -> Comparator.comparingLong(Stats::turns);
            case "total_cost" -> Comparator.comparingDouble(Stats::totalCost);
            case "total_tokens" -> Comparator.comparingLong(Stats::totalTokens);
            case "tool_call_count" -> Comparator.comparingLong(Stats::toolCallCount);
            case "user_id" -> Comparator.comparing(Stats::userId);
            case "first_seen" -> Comparator.comparing(Stats::firstSeen);
            default -> Comparator.comparing(Stats::lastSeen);
        };
        return Ordering.page(Ordering.largestFirst(stats, comparator, order.ascending()), page);
    }

    static List<UserStats> perUser(List<UserConversation> conversations) {
        Map<String, List<UserConversation>> byUser = new LinkedHashMap<>();
        for (UserConversation conversation : conversations) {
            byUser.computeIfAbsent(conversation.userId(), user -> new ArrayList<>()).add(conversation);
        }
        List<UserStats> stats = new ArrayList<>(byUser.size());
        byUser.forEach((user, own) -> stats.add(perUser(user, own)));
        return stats;
    }

    private static UserStats perUser(String user, List<UserConversation> conversations) {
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
        return new UserStats(user, count, calls, (double) calls / count, (long) turns[0], Percentiles.of(turns, 0.5), cost / count,
                cost, flagged, tokens, lastSeen);
    }

    static List<UserStats> pageUsers(List<UserStats> stats, SortOrder order, Page.Request page) {
        Comparator<UserStats> comparator = switch (order.by()) {
            case "conversation_count" -> Comparator.comparingLong(UserStats::conversationCount);
            case "total_calls" -> Comparator.comparingLong(UserStats::totalCalls);
            case "avg_turns" -> Comparator.comparingDouble(UserStats::avgTurns);
            case "min_turns" -> Comparator.comparingLong(UserStats::minTurns);
            case "median_turns" -> Comparator.comparingDouble(UserStats::medianTurns);
            case "avg_conversation_cost" -> Comparator.comparingDouble(UserStats::avgCostPerConversation);
            case "flagged_conversation_count" -> Comparator.comparingLong(UserStats::flaggedConversationCount);
            case "total_tokens" -> Comparator.comparingLong(UserStats::totalTokens);
            case "last_seen" -> Comparator.comparing(UserStats::lastSeen);
            default -> Comparator.comparingDouble(UserStats::totalCost);
        };
        return Ordering.page(Ordering.largestFirst(stats, comparator, order.ascending()), page);
    }

    /** At least one turn, in time order; the user is the last one named. */
    public static DetailStats detail(List<AiTrace> turns) {
        double cost = 0;
        String user = "";
        for (AiTrace turn : turns) {
            cost += turn.totalCost();
            user = turn.userId().isEmpty() ? user : turn.userId();
        }
        return new DetailStats(turns.size(), turns.stream().mapToLong(AiTrace::totalTokens).sum(), cost,
                turns.stream().mapToLong(AiTrace::toolCallCount).sum(),
                (double) turns.stream().mapToLong(AiTrace::duration).sum() / turns.size() / 1e6,
                distinct(turns.stream().map(AiTrace::model).filter(model -> !model.isEmpty())),
                turns.stream().anyMatch(AiTrace::flagged),
                distinct(turns.stream().map(AiTrace::flaggedTerms).filter(Objects::nonNull).flatMap(Collection::stream)),
                user, turns.getFirst().recordedAt(), turns.getLast().recordedAt());
    }

    private static List<String> distinct(Stream<String> values) {
        List<String> result = values.distinct().sorted().toList();
        return result.isEmpty() ? null : result;
    }
}
