package com.tracewayapp.traceway.dto.telemetry;

import com.tracewayapp.traceway.json.OmitEmpty;
import com.tracewayapp.traceway.models.telemetry.AiTrace;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.jspecify.annotations.Nullable;

/** One LLM call; {@code duration} is in nanoseconds, costs are in dollars. */
public record AiTraceResponse(
        UUID id,
        UUID projectId,
        Instant recordedAt,
        long duration,
        int statusCode,
        String model,
        String responseModel,
        String provider,
        String operation,
        long inputTokens,
        long outputTokens,
        long totalTokens,
        long cachedTokens,
        long reasoningTokens,
        double inputCost,
        double outputCost,
        double totalCost,
        String traceName,
        String userId,
        String finishReason,
        String serverName,
        String appVersion,
        String storageKey,
        @Nullable Map<String, String> attributes,
        String traceId,
        String spanId,
        @OmitEmpty String parentSpanId,
        boolean isRoot,
        String conversationId,
        long toolCallCount,
        @Nullable List<String> toolNames,
        boolean flagged,
        @Nullable List<String> flaggedTerms) {

    public static AiTraceResponse of(AiTrace call) {
        return new AiTraceResponse(call.id(), call.projectId(), call.recordedAt(), call.duration(), call.statusCode(),
                call.model(), call.responseModel(), call.provider(), call.operation(), call.inputTokens(), call.outputTokens(),
                call.totalTokens(), call.cachedTokens(), call.reasoningTokens(), call.inputCost(), call.outputCost(),
                call.totalCost(), call.traceName(), call.userId(), call.finishReason(), call.serverName(), call.appVersion(),
                call.storageKey(), call.attributes(), call.traceId(), call.spanId(), call.parentSpanId(), call.isRoot(),
                call.conversationId(), call.toolCallCount(), call.toolNames(), call.flagged(), call.flaggedTerms());
    }
}
