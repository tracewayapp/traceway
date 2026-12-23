package com.tracewayapp.traceway.telemetry.store;

import com.tracewayapp.traceway.telemetry.model.ExceptionStackTrace;

import java.util.List;

public final class SqliteExceptionRepository implements ExceptionRepository {
    @Override
    public void insert(List<ExceptionStackTrace> exceptions) {
        SqliteInserts.insert("exceptions_v2", """
                id, project_id, trace_id, span_id, trace_type, exception_hash, stack_trace, recorded_at, attributes, app_version, \
                server_name, is_message, session_id""", exceptions, e -> new Object[] {
                    e.id(), e.projectId(), e.traceId(), e.spanId(), e.traceType(), e.exceptionHash(), e.stackTrace(),
                    e.recordedAt(), SqliteInserts.json(e.attributes()), e.appVersion(), e.serverName(), e.isMessage(),
                    e.sessionId()});
    }
}
