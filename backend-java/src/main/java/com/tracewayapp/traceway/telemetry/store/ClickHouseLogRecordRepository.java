package com.tracewayapp.traceway.telemetry.store;

import com.tracewayapp.traceway.db.clickhouse.InsertStatement;
import com.tracewayapp.traceway.db.clickhouse.Partition;
import com.tracewayapp.traceway.telemetry.model.LogRecord;
import jakarta.inject.Inject;
import jakarta.inject.Singleton;

import java.util.List;

@Singleton
public final class ClickHouseLogRecordRepository implements LogRecordRepository {
    private static final InsertStatement INSERT = InsertStatement.of("log_records", """
            id, project_id, timestamp, trace_id, span_id, trace_flags, severity_text, severity_number, service_name, body, \
            resource_schema_url, resource_attributes, scope_schema_url, scope_name, scope_version, scope_attributes, \
            log_attributes""", Partition.daily("timestamp"));

    private final ClickHouseInserts clickHouseInserts;

    @Inject
    ClickHouseLogRecordRepository(ClickHouseInserts clickHouseInserts) {
        this.clickHouseInserts = clickHouseInserts;
    }

    @Override
    public void insert(List<LogRecord> records) {
        clickHouseInserts.insert(INSERT, records, r -> new Object[] {
            r.id(), r.projectId(), r.timestamp(), r.traceId(), r.spanId(), r.traceFlags(), r.severityText(),
            r.severityNumber(), r.serviceName(), r.body(), r.resourceSchemaUrl(),
            r.resourceAttributes(), r.scopeSchemaUrl(), r.scopeName(), r.scopeVersion(),
            r.scopeAttributes(), r.logAttributes(),
        });
    }
}
