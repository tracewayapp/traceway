package com.tracewayapp.traceway.repositories.telemetry.embedded;

import com.tracewayapp.traceway.config.EmbeddedStorage;
import com.tracewayapp.traceway.models.telemetry.ExceptionStackTrace;
import com.tracewayapp.traceway.repositories.telemetry.AttributeText;
import com.tracewayapp.traceway.repositories.telemetry.ExceptionRepository;
import java.util.List;
import org.springframework.stereotype.Repository;

@Repository
@EmbeddedStorage
class EmbeddedExceptionRepository implements ExceptionRepository {
    private static final TableRows<ExceptionStackTrace> EXCEPTIONS = new TableRows<>("exceptions_v2", """
            id, project_id, trace_id, span_id, trace_type, exception_hash, stack_trace, recorded_at, attributes, app_version, \
            server_name, is_message, session_id""", e -> new Object[] {
                e.id(), e.projectId(), e.traceId(), e.spanId(), e.traceType(), e.exceptionHash(), e.stackTrace(),
                e.recordedAt(), AttributeText.json(e.attributes()), e.appVersion(), e.serverName(), e.isMessage(),
                e.sessionId()});

    private final RowWriter writer;

    EmbeddedExceptionRepository(RowWriter writer) {
        this.writer = writer;
    }

    @Override
    public void insert(List<ExceptionStackTrace> exceptions) {
        writer.write(EXCEPTIONS, exceptions);
    }
}
