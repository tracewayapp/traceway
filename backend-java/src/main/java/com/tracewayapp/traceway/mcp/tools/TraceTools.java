package com.tracewayapp.traceway.mcp.tools;

import com.tracewayapp.traceway.json.GoJson;
import com.tracewayapp.traceway.json.Nullable;
import com.tracewayapp.traceway.json.OmitEmpty;
import com.tracewayapp.traceway.mcp.api.ApiException;
import com.tracewayapp.traceway.mcp.json.Description;
import com.tracewayapp.traceway.mcp.json.Embedded;
import com.tracewayapp.traceway.mcp.json.GoStruct;
import com.tracewayapp.traceway.mcp.json.RawJson;
import com.tracewayapp.traceway.mcp.json.Required;
import com.tracewayapp.traceway.mcp.json.ToolInput;

import java.util.List;
import java.util.UUID;

/** Task runs, AI traces and whole distributed traces. */
final class TraceTools {
    static final List<Tool> READ = List.of(
            Tool.of("get_task", Effect.READ, """
                    Get one background task run by id: the task, its span waterfall, and any linked \
                    exception/messages.""",
                    GetTask.class, TaskDetailResponse.class, TraceTools::task),
            Tool.of("get_ai_trace", Effect.READ, "Get one AI trace by id: token and cost stats plus the stored conversation.",
                    GetAiTrace.class, AiTraceDetailResponse.class, TraceTools::aiTrace),
            Tool.of("get_trace", Effect.READ, """
                    Get a distributed trace by trace id (32 hex characters, the traceId of any occurrence or \
                    request): every endpoint/task/AI-trace/exception node sharing the trace id, across services \
                    and across all projects the user can see (no project_id param). Each node carries its spanId \
                    and parentEntitySpanId, the spanId of the node it sits under, so the call chain can be \
                    rebuilt. Usually the single highest-value root-cause call: it stitches one logical request \
                    together end to end. The lookup window is 48h around recorded_at.""",
                    GetTrace.class, DistributedTraceResponse.class, TraceTools::trace));

    private TraceTools() {}

    @ToolInput
    @GoStruct("mcpserver.getTaskIn")
    record GetTask(
            @Embedded ProjectIn project,
            @Description("The task run's UUID, from a dashboard /tasks/<task>/<taskId> URL or a distributed trace node.")
            @Required String id,
            @Description("""
                    REQUIRED for a fast lookup: the record's timestamp, RFC3339. Approximate is fine (within \
                    24h). Recover it from the dashboard URL's ?t= param or the trace node; see \
                    traceway://knowledge/timestamps. Never pass the current time for an old record.""")
            @Required String recordedAt) {}

    record TaskDetailResponse(
            @Nullable Task task,
            @OmitEmpty @Nullable SpanGraphStatus spanGraphStatus,
            List<Span> spans,
            boolean hasSpans,
            @OmitEmpty @Nullable LinkedException exception,
            List<LinkedMessage> messages) {}

    private static TaskDetailResponse task(ToolCall call, GetTask in) throws ToolException, ApiException {
        return RecordLookup.read(call, in.project, "/api/tasks/", in.id, in.recordedAt, TaskDetailResponse.class);
    }

    @ToolInput
    @GoStruct("mcpserver.getAiTraceIn")
    record GetAiTrace(
            @Embedded ProjectIn project,
            @Description("""
                    The AI trace's UUID, from a dashboard /ai-traces/<traceName>/<traceId> URL or a distributed \
                    trace node.""")
            @Required String id,
            @Description("""
                    REQUIRED for a fast lookup: the record's timestamp, RFC3339. Approximate is fine (within \
                    24h). Recover it from the dashboard URL's ?t= param or the trace node; see \
                    traceway://knowledge/timestamps. Never pass the current time for an old record.""")
            @Required String recordedAt) {}

    record AiTraceDetailResponse(
            @Nullable AiTrace aiTrace,
            @OmitEmpty @Nullable SpanGraphStatus spanGraphStatus,
            List<Span> spans,
            @OmitEmpty RawJson conversation) {}

    private static AiTraceDetailResponse aiTrace(ToolCall call, GetAiTrace in) throws ToolException, ApiException {
        return RecordLookup.read(call, in.project, "/api/ai-traces/", in.id, in.recordedAt, AiTraceDetailResponse.class);
    }

    @ToolInput
    @GoStruct("mcpserver.getTraceIn")
    record GetTrace(
            @Description("""
                    The trace id: 32 hex characters, from an occurrence's or request's traceId. A dashed UUID is \
                    accepted too.""")
            @Required String id,
            @Description("""
                    REQUIRED for a fast lookup: any participating record's timestamp, RFC3339. Approximate is \
                    fine (within 48h for traces). Reuse the occurrence's recordedAt that gave you the trace id. \
                    Never pass the current time for an old trace.""")
            @Required String recordedAt) {}

    record DistributedTraceResponse(
            String traceId,
            List<DistributedTraceNode> nodes) {}

    record DistributedTraceNode(
            UUID projectId,
            String projectName,
            String traceType,
            String traceId,
            String spanId,
            @OmitEmpty @Nullable Endpoint endpoint,
            @OmitEmpty @Nullable Task task,
            @OmitEmpty @Nullable AiTrace aiTrace,
            @OmitEmpty @Nullable SpanGraphStatus spanGraphStatus,
            List<Span> spans,
            @OmitEmpty @Nullable LinkedException exception,
            @OmitEmpty String parentEntitySpanId) {}

    /** Not bound to a project: the API finds the trace in every project the caller can see. */
    private static DistributedTraceResponse trace(ToolCall call, GetTrace in) throws ToolException, ApiException {
        ToolCall.traceId("id", in.id);
        return call.api().post("/api/distributed-traces/" + in.id,
                GoJson.h("recordedAt", ToolCall.timestamp("recorded_at", in.recordedAt)), DistributedTraceResponse.class);
    }
}
