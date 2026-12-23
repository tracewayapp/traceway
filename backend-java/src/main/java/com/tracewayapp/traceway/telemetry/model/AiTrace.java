package com.tracewayapp.traceway.telemetry.model;

import com.tracewayapp.traceway.json.OmitEmpty;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/** A row of ai_traces_v2: one LLM call. */
public record AiTrace(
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
        Map<String, String> attributes,
        String traceId,
        String spanId,
        @OmitEmpty String parentSpanId,
        boolean isRoot,
        String conversationId,
        long toolCallCount,
        List<String> toolNames,
        boolean flagged,
        List<String> flaggedTerms) {}
