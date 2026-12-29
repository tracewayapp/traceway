package com.tracewayapp.traceway.repositories.telemetry.clickhouse;

import com.tracewayapp.traceway.config.ClickHouseStorage;
import com.tracewayapp.traceway.db.clickhouse.InsertStatement;
import com.tracewayapp.traceway.db.clickhouse.Partition;
import com.tracewayapp.traceway.models.telemetry.LogRecord;
import com.tracewayapp.traceway.repositories.telemetry.LogRecordRepository;
import com.tracewayapp.traceway.repositories.telemetry.LogRows;
import com.tracewayapp.traceway.util.Uuids;
import java.util.List;
import java.util.UUID;
import org.jspecify.annotations.Nullable;
import org.springframework.stereotype.Repository;

@Repository
@ClickHouseStorage
public class ClickHouseLogRecordRepository implements LogRecordRepository {
    static final InsertStatement INSERT = InsertStatement.of("log_records", """
            id, project_id, timestamp, trace_id, span_id, trace_flags, severity_text, severity_number, service_name, body, \
            resource_schema_url, resource_attributes, scope_schema_url, scope_name, scope_version, scope_attributes, \
            log_attributes""", Partition.daily("timestamp"));

    private final ClickHouseInserts clickHouseInserts;
    private final BlockPool<NativeLogRows.Columns> blocks;

    ClickHouseLogRecordRepository(ClickHouseInserts clickHouseInserts) {
        this.clickHouseInserts = clickHouseInserts;
        this.blocks = new BlockPool<>(INSERT, clickHouseInserts, NativeLogRows.Columns::new);
    }

    @Override
    public @Nullable LogRows newRows(UUID projectId) {
        NativeLogRows.Columns columns = blocks.take();
        return columns == null ? null : new NativeLogRows(blocks, columns, projectId, Uuids.forRows());
    }

    @Override
    public void insert(List<LogRecord> records) {
        clickHouseInserts.insert(INSERT, records, ClickHouseLogRecordRepository::values);
    }

    static Object[] values(LogRecord r) {
        return new Object[] {
            r.id(), r.projectId(), r.timestamp(), r.traceId(), r.spanId(), r.traceFlags(), r.severityText(),
            r.severityNumber(), r.serviceName(), r.body(), r.resourceSchemaUrl(),
            r.resourceAttributes(), r.scopeSchemaUrl(), r.scopeName(), r.scopeVersion(),
            r.scopeAttributes(), r.logAttributes(),
        };
    }
}
