package com.tracewayapp.traceway.repositories.telemetry.embedded;

import com.tracewayapp.traceway.config.EmbeddedStorage;
import com.tracewayapp.traceway.models.telemetry.AiTrace;
import com.tracewayapp.traceway.repositories.telemetry.AiTraceRepository;
import com.tracewayapp.traceway.repositories.telemetry.AttributeText;
import java.util.List;
import org.springframework.stereotype.Repository;

@Repository
@EmbeddedStorage
class EmbeddedAiTraceRepository implements AiTraceRepository {
    private static final TableRows<AiTrace> AI_TRACES = new TableRows<>("ai_traces_v2", """
            id, project_id, recorded_at, duration, status_code, model, response_model, provider, operation, input_tokens, \
            output_tokens, total_tokens, cached_tokens, reasoning_tokens, input_cost, output_cost, total_cost, trace_name, \
            user_id, finish_reason, server_name, app_version, storage_key, attributes, trace_id, span_id, parent_span_id, \
            is_root, conversation_id, tool_call_count, tool_names, flagged, flagged_terms""", t -> new Object[] {
                t.id(), t.projectId(), t.recordedAt(), t.duration(), t.statusCode(), t.model(), t.responseModel(),
                t.provider(), t.operation(), t.inputTokens(), t.outputTokens(), t.totalTokens(), t.cachedTokens(),
                t.reasoningTokens(), t.inputCost(), t.outputCost(), t.totalCost(), t.traceName(), t.userId(), t.finishReason(),
                t.serverName(), t.appVersion(), t.storageKey(), AttributeText.json(t.attributes()), t.traceId(), t.spanId(),
                t.parentSpanId(), t.isRoot(), t.conversationId(), t.toolCallCount(), AttributeText.csv(t.toolNames()),
                t.flagged(), AttributeText.csv(t.flaggedTerms())});

    private final RowWriter writer;

    EmbeddedAiTraceRepository(RowWriter writer) {
        this.writer = writer;
    }

    @Override
    public void insert(List<AiTrace> traces) {
        writer.write(AI_TRACES, traces);
    }
}
