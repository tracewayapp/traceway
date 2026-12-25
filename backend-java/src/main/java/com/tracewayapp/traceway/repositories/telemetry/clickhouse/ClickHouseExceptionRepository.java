package com.tracewayapp.traceway.repositories.telemetry.clickhouse;

import com.tracewayapp.traceway.config.ClickHouseStorage;
import com.tracewayapp.traceway.db.clickhouse.InsertStatement;
import com.tracewayapp.traceway.db.clickhouse.Partition;
import com.tracewayapp.traceway.models.telemetry.ExceptionStackTrace;
import com.tracewayapp.traceway.repositories.telemetry.AttributeText;
import com.tracewayapp.traceway.repositories.telemetry.ExceptionRepository;
import java.util.List;
import org.springframework.stereotype.Repository;

@Repository
@ClickHouseStorage
public class ClickHouseExceptionRepository implements ExceptionRepository {
    private static final InsertStatement INSERT = InsertStatement.of("exceptions_v2", """
            id, project_id, trace_id, span_id, trace_type, exception_hash, stack_trace, recorded_at, attributes, app_version, \
            server_name, is_message, session_id""", Partition.daily("recorded_at"));

    private final ClickHouseInserts clickHouseInserts;

    ClickHouseExceptionRepository(ClickHouseInserts clickHouseInserts) {
        this.clickHouseInserts = clickHouseInserts;
    }

    @Override
    public void insert(List<ExceptionStackTrace> exceptions) {
        clickHouseInserts.insert(INSERT, exceptions, e -> new Object[] {
            e.id(), e.projectId(), e.traceId(), e.spanId(), e.traceType(), e.exceptionHash(), e.stackTrace(),
            e.recordedAt(), AttributeText.json(e.attributes()), e.appVersion(), e.serverName(), e.isMessage(),
            e.sessionId(),
        });
    }
}
