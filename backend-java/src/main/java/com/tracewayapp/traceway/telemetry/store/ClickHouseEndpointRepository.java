package com.tracewayapp.traceway.telemetry.store;

import com.tracewayapp.traceway.db.clickhouse.InsertStatement;
import com.tracewayapp.traceway.db.clickhouse.Partition;
import com.tracewayapp.traceway.telemetry.model.Endpoint;

import java.util.List;

public final class ClickHouseEndpointRepository implements EndpointRepository {
    private static final InsertStatement INSERT = InsertStatement.of("endpoints_v2", """
            id, project_id, endpoint, duration, recorded_at, status_code, body_size, client_ip, attributes, app_version, \
            server_name, trace_id, span_id, parent_span_id, is_stream, is_root""", Partition.daily("recorded_at"));

    @Override
    public void insert(List<Endpoint> endpoints) {
        ClickHouseInserts.insert(INSERT, endpoints, e -> new Object[] {
            e.id(), e.projectId(), e.endpoint(), e.duration(), e.recordedAt(), e.statusCode(), e.bodySize(), e.clientIP(),
            EmbeddedTables.json(e.attributes()), e.appVersion(), e.serverName(), e.traceId(), e.spanId(),
            e.parentSpanId(), e.isStream(), e.isRoot(),
        });
    }
}
