package com.tracewayapp.traceway.telemetry.store;

import com.tracewayapp.traceway.db.clickhouse.InsertStatement;
import com.tracewayapp.traceway.db.clickhouse.Partition;
import com.tracewayapp.traceway.telemetry.model.ExceptionStackTrace;

import java.util.List;

public final class ClickHouseExceptionRepository implements ExceptionRepository {
    private static final InsertStatement INSERT = InsertStatement.of("exceptions_v2", """
            id, project_id, trace_id, span_id, trace_type, exception_hash, stack_trace, recorded_at, attributes, app_version, \
            server_name, is_message, session_id""", Partition.daily("recorded_at"));

    @Override
    public void insert(List<ExceptionStackTrace> exceptions) {
        ClickHouseInserts.insert(INSERT, exceptions, e -> new Object[] {
            e.id(), e.projectId(), e.traceId(), e.spanId(), e.traceType(), e.exceptionHash(), e.stackTrace(),
            e.recordedAt(), EmbeddedTables.json(e.attributes()), e.appVersion(), e.serverName(), e.isMessage(),
            e.sessionId(),
        });
    }
}
