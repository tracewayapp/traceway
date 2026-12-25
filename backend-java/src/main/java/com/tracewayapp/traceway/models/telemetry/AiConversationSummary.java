package com.tracewayapp.traceway.models.telemetry;

import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.Objects;
import java.util.stream.Stream;
import org.jspecify.annotations.Nullable;

/**
 * The turns of one conversation added up.
 *
 * @param avgDuration in milliseconds
 * @param userId the last one named
 */
public record AiConversationSummary(long turns, long totalTokens, double totalCost, long toolCallCount, double avgDuration,
        @Nullable List<String> models, boolean flagged, @Nullable List<String> flaggedTerms, String userId, Instant firstSeen,
        Instant lastSeen) {

    /** @param turns at least one, in time order */
    public static AiConversationSummary of(List<AiTrace> turns) {
        double cost = 0;
        String user = "";
        for (AiTrace turn : turns) {
            cost += turn.totalCost();
            user = turn.userId().isEmpty() ? user : turn.userId();
        }
        return new AiConversationSummary(turns.size(), turns.stream().mapToLong(AiTrace::totalTokens).sum(), cost,
                turns.stream().mapToLong(AiTrace::toolCallCount).sum(),
                (double) turns.stream().mapToLong(AiTrace::duration).sum() / turns.size() / 1e6,
                distinct(turns.stream().map(AiTrace::model).filter(model -> !model.isEmpty())),
                turns.stream().anyMatch(AiTrace::flagged),
                distinct(turns.stream().map(AiTrace::flaggedTerms).filter(Objects::nonNull).flatMap(Collection::stream)),
                user, turns.getFirst().recordedAt(), turns.getLast().recordedAt());
    }

    private static @Nullable List<String> distinct(Stream<String> values) {
        List<String> result = values.distinct().sorted().toList();
        return result.isEmpty() ? null : result;
    }
}
