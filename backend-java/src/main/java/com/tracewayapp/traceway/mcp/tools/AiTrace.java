package com.tracewayapp.traceway.mcp.tools;

import com.tracewayapp.traceway.json.OmitEmpty;
import com.tracewayapp.traceway.mcp.json.GoInt;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/** One call of a language model. */
record AiTrace(
        UUID id,
        UUID projectId,
        OffsetDateTime recordedAt,
        long duration,
        @GoInt(GoInt.Width.UINT8) long statusCode,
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
