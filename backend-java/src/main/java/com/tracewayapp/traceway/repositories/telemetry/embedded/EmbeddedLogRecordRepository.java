package com.tracewayapp.traceway.repositories.telemetry.embedded;

import com.tracewayapp.traceway.config.EmbeddedStorage;
import com.tracewayapp.traceway.models.telemetry.LogRecord;
import com.tracewayapp.traceway.repositories.telemetry.AttributeText;
import com.tracewayapp.traceway.repositories.telemetry.LogRecordRepository;
import java.util.List;
import org.springframework.stereotype.Repository;

@Repository
@EmbeddedStorage
class EmbeddedLogRecordRepository implements LogRecordRepository {
    private static final TableRows<LogRecord> LOG_RECORDS = new TableRows<>("log_records", """
            id, project_id, timestamp, trace_id, span_id, trace_flags, severity_text, severity_number, service_name, body, \
            resource_schema_url, resource_attributes, scope_schema_url, scope_name, scope_version, scope_attributes, \
            log_attributes""", r -> new Object[] {
                r.id(), r.projectId(), r.timestamp(), r.traceId(), r.spanId(), r.traceFlags(), r.severityText(),
                r.severityNumber(), r.serviceName(), r.body(), r.resourceSchemaUrl(),
                AttributeText.json(r.resourceAttributes()), r.scopeSchemaUrl(), r.scopeName(), r.scopeVersion(),
                AttributeText.json(r.scopeAttributes()), AttributeText.json(r.logAttributes())});

    private final RowWriter writer;

    EmbeddedLogRecordRepository(RowWriter writer) {
        this.writer = writer;
    }

    @Override
    public void insert(List<LogRecord> records) {
        writer.write(LOG_RECORDS, records);
    }
}
