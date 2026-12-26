package com.tracewayapp.traceway.repositories.telemetry.embedded;

import com.tracewayapp.traceway.config.EmbeddedStorage;
import com.tracewayapp.traceway.models.telemetry.LogRecord;
import com.tracewayapp.traceway.repositories.telemetry.AttributeText;
import com.tracewayapp.traceway.repositories.telemetry.LogRecordRepository;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.stereotype.Repository;

@Repository
@EmbeddedStorage
class EmbeddedLogRecordRepository implements LogRecordRepository {
    private static final String COLUMNS = """
            id, project_id, timestamp, trace_id, span_id, trace_flags, severity_text, severity_number, service_name, body, \
            resource_schema_url, resource_attributes, scope_schema_url, scope_name, scope_version, scope_attributes, \
            log_attributes""";

    private final RowWriter writer;

    EmbeddedLogRecordRepository(RowWriter writer) {
        this.writer = writer;
    }

    @Override
    public void insert(List<LogRecord> records) {
        // The records of one upload hold the same maps for their resource and scope, so each is written as JSON once.
        Map<Map<String, String>, String> shared = new IdentityHashMap<>();
        writer.write(new TableRows<>("log_records", COLUMNS, record -> values(record, shared)), records);
    }

    private static Object[] values(LogRecord r, Map<Map<String, String>, String> shared) {
        return new Object[] {
            r.id(), r.projectId(), r.timestamp(), r.traceId(), r.spanId(), r.traceFlags(), r.severityText(), r.severityNumber(),
            r.serviceName(), r.body(), r.resourceSchemaUrl(), shared.computeIfAbsent(r.resourceAttributes(), AttributeText::json),
            r.scopeSchemaUrl(), r.scopeName(), r.scopeVersion(), shared.computeIfAbsent(r.scopeAttributes(), AttributeText::json),
            AttributeText.json(r.logAttributes())};
    }
}
