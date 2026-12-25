package com.tracewayapp.traceway.repositories.telemetry;

/**
 * The trace tables V2 replaced, in the order a day is copied: entities before what hangs off them, so a day is usable as soon
 * as its endpoints are in.
 */
public enum LegacyTable {
    ENDPOINTS("endpoints", "endpoints_v2", """
            id, project_id, endpoint, duration, recorded_at, status_code, body_size, client_ip, attributes, app_version,             server_name, distributed_trace_id, span_id, is_stream, is_root"""),
    TASKS("tasks", "tasks_v2", """
            id, project_id, task_name, duration, recorded_at, client_ip, attributes, app_version, server_name,             distributed_trace_id, span_id, is_root"""),
    AI_TRACES("ai_traces", "ai_traces_v2", """
            id, project_id, recorded_at, duration, status_code, model, response_model, provider, operation, input_tokens,             output_tokens, total_tokens, cached_tokens, reasoning_tokens, input_cost, output_cost, total_cost, trace_name,             user_id, finish_reason, server_name, app_version, storage_key, attributes, distributed_trace_id, is_root,             conversation_id, tool_call_count, tool_names, flagged, flagged_terms"""),
    EXCEPTIONS("exception_stack_traces", "exceptions_v2", """
            id, project_id, trace_id, trace_type, exception_hash, stack_trace, recorded_at, attributes, app_version,             server_name, is_message, distributed_trace_id, session_id"""),
    SPANS("spans", "spans_v2", """
            project_id, id, trace_id, parent_span_id, name, start_time, duration, recorded_at, attributes""");

    private final String source;
    private final String target;
    private final String columns;

    LegacyTable(String source, String target, String columns) {
        this.source = source;
        this.target = target;
        this.columns = columns;
    }

    /** The name of the old table, which is also its name in the saved progress. */
    public String source() {
        return source;
    }

    public String target() {
        return target;
    }

    /**
     * Every column that is copied. Ordering by all of them keeps pages apart when rows share a time and an id; identical rows
     * are retries, which are interchangeable.
     */
    public String columns() {
        return columns;
    }
}
