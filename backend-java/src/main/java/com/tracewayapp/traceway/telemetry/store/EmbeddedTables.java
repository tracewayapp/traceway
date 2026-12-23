package com.tracewayapp.traceway.telemetry.store;

import com.tracewayapp.traceway.json.GoJson;
import com.tracewayapp.traceway.telemetry.model.AiTrace;
import com.tracewayapp.traceway.telemetry.model.Endpoint;
import com.tracewayapp.traceway.telemetry.model.ExceptionStackTrace;
import com.tracewayapp.traceway.telemetry.model.LogRecord;
import com.tracewayapp.traceway.telemetry.model.MetricExemplar;
import com.tracewayapp.traceway.telemetry.model.MetricPoint;
import com.tracewayapp.traceway.telemetry.model.Profile;
import com.tracewayapp.traceway.telemetry.model.ProfileSample;
import com.tracewayapp.traceway.telemetry.model.SessionRecording;
import com.tracewayapp.traceway.telemetry.model.Task;
import java.util.List;
import java.util.Map;

/** The telemetry tables of the embedded stores, whose columns have the same names in SQLite and DuckDB. */
final class EmbeddedTables {
    private EmbeddedTables() {}

    static final TableRows<Endpoint> ENDPOINTS = new TableRows<>("endpoints_v2", """
            id, project_id, endpoint, duration, recorded_at, status_code, body_size, client_ip, attributes, app_version, \
            server_name, trace_id, span_id, parent_span_id, is_stream, is_root""", e -> new Object[] {
                e.id(), e.projectId(), e.endpoint(), e.duration(), e.recordedAt(), e.statusCode(), e.bodySize(), e.clientIP(),
                json(e.attributes()), e.appVersion(), e.serverName(), e.traceId(), e.spanId(), e.parentSpanId(), e.isStream(),
                e.isRoot()});

    static final TableRows<Task> TASKS = new TableRows<>("tasks_v2", """
            id, project_id, task_name, duration, recorded_at, client_ip, attributes, app_version, server_name, trace_id, \
            span_id, parent_span_id, is_root""", t -> new Object[] {
                t.id(), t.projectId(), t.taskName(), t.duration(), t.recordedAt(), t.clientIP(), json(t.attributes()),
                t.appVersion(), t.serverName(), t.traceId(), t.spanId(), t.parentSpanId(), t.isRoot()});

    static final TableRows<ExceptionStackTrace> EXCEPTIONS = new TableRows<>("exceptions_v2", """
            id, project_id, trace_id, span_id, trace_type, exception_hash, stack_trace, recorded_at, attributes, app_version, \
            server_name, is_message, session_id""", e -> new Object[] {
                e.id(), e.projectId(), e.traceId(), e.spanId(), e.traceType(), e.exceptionHash(), e.stackTrace(),
                e.recordedAt(), json(e.attributes()), e.appVersion(), e.serverName(), e.isMessage(), e.sessionId()});

    static final TableRows<AiTrace> AI_TRACES = new TableRows<>("ai_traces_v2", """
            id, project_id, recorded_at, duration, status_code, model, response_model, provider, operation, input_tokens, \
            output_tokens, total_tokens, cached_tokens, reasoning_tokens, input_cost, output_cost, total_cost, trace_name, \
            user_id, finish_reason, server_name, app_version, storage_key, attributes, trace_id, span_id, parent_span_id, \
            is_root, conversation_id, tool_call_count, tool_names, flagged, flagged_terms""", t -> new Object[] {
                t.id(), t.projectId(), t.recordedAt(), t.duration(), t.statusCode(), t.model(), t.responseModel(),
                t.provider(), t.operation(), t.inputTokens(), t.outputTokens(), t.totalTokens(), t.cachedTokens(),
                t.reasoningTokens(), t.inputCost(), t.outputCost(), t.totalCost(), t.traceName(), t.userId(),
                t.finishReason(), t.serverName(), t.appVersion(), t.storageKey(), json(t.attributes()), t.traceId(),
                t.spanId(), t.parentSpanId(), t.isRoot(), t.conversationId(), t.toolCallCount(), csv(t.toolNames()),
                t.flagged(), csv(t.flaggedTerms())});

    static final TableRows<LogRecord> LOG_RECORDS = new TableRows<>("log_records", """
            id, project_id, timestamp, trace_id, span_id, trace_flags, severity_text, severity_number, service_name, body, \
            resource_schema_url, resource_attributes, scope_schema_url, scope_name, scope_version, scope_attributes, \
            log_attributes""", r -> new Object[] {
                r.id(), r.projectId(), r.timestamp(), r.traceId(), r.spanId(), r.traceFlags(), r.severityText(),
                r.severityNumber(), r.serviceName(), r.body(), r.resourceSchemaUrl(), json(r.resourceAttributes()),
                r.scopeSchemaUrl(), r.scopeName(), r.scopeVersion(), json(r.scopeAttributes()), json(r.logAttributes())});

    static final TableRows<MetricPoint> METRIC_POINTS = new TableRows<>("metric_points",
            "project_id, name, value, tags, recorded_at", p -> new Object[] {
                p.projectId(), p.name(), p.value(), json(p.tags()), p.recordedAt()});

    static final TableRows<MetricExemplar> METRIC_EXEMPLARS = new TableRows<>("metric_exemplars",
            "project_id, name, recorded_at, dims, value, session_id, target", e -> new Object[] {
                e.projectId(), e.name(), e.recordedAt(), json(e.dims()), e.value(), e.sessionId(), e.target()});

    static final TableRows<SessionRecording> SESSION_RECORDINGS = new TableRows<>("session_recordings",
            "id, project_id, exception_id, session_id, segment_index, file_path, recorded_at, ended_at", r -> new Object[] {
                r.id(), r.projectId(), r.exceptionId(), r.sessionId(), r.segmentIndex(), r.filePath(), r.recordedAt(),
                r.endedAt()});

    /** No profile format says which trace it belongs to, so the trace columns stay empty. */
    static final TableRows<ProfileSample> PROFILE_SAMPLES = new TableRows<>("profiling_samples", """
            project_id, profile_id, service_name, type, unit, is_gauge, start_time, end_time, stack_hash, value, labels, \
            server_name, app_version, trace_id, span_id""", s -> new Object[] {
                s.projectId(), s.profileId(), s.serviceName(), s.type(), s.unit(), s.gauge(), s.start(), s.end(),
                s.stackHash(), s.value(), json(s.labels()), s.serverName(), s.appVersion(), "", ""});

    static final TableRows<Profile> PROFILES = new TableRows<>("profiles", """
            id, project_id, recorded_at, duration, service_name, profile_type, unit, is_gauge, sample_count, total_value, \
            server_name, app_version, attributes, storage_key, trace_id, span_id""", p -> new Object[] {
                p.id(), p.projectId(), p.recordedAt(), p.duration().toNanos(), p.serviceName(), p.type(), p.unit(),
                p.gauge(), p.sampleCount(), p.totalValue(), p.serverName(), p.appVersion(), "{}", p.storageKey(), "", ""});

    /** An attribute map column: sorted JSON, {@code {}} for none. */
    static String json(Map<String, String> attributes) {
        return attributes == null || attributes.isEmpty() ? "{}" : GoJson.encodeString(attributes);
    }

    /** A list column of the AI trace table. */
    private static String csv(List<String> values) {
        return values == null ? "" : String.join(",", values);
    }
}
