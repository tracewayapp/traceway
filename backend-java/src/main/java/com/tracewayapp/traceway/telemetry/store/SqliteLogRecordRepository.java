package com.tracewayapp.traceway.telemetry.store;

import com.tracewayapp.traceway.telemetry.model.LogRecord;

import java.util.List;

public final class SqliteLogRecordRepository implements LogRecordRepository {
    @Override
    public void insert(List<LogRecord> records) {
        SqliteInserts.insert("log_records", """
                id, project_id, timestamp, trace_id, span_id, trace_flags, severity_text, severity_number, service_name, body, \
                resource_schema_url, resource_attributes, scope_schema_url, scope_name, scope_version, scope_attributes, \
                log_attributes""", records, r -> new Object[] {
                    r.id(), r.projectId(), r.timestamp(), r.traceId(), r.spanId(), r.traceFlags(), r.severityText(),
                    r.severityNumber(), r.serviceName(), r.body(), r.resourceSchemaUrl(),
                    SqliteInserts.json(r.resourceAttributes()), r.scopeSchemaUrl(), r.scopeName(), r.scopeVersion(),
                    SqliteInserts.json(r.scopeAttributes()), SqliteInserts.json(r.logAttributes())});
    }
}
