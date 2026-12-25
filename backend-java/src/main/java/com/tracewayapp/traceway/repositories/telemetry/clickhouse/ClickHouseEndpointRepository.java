package com.tracewayapp.traceway.repositories.telemetry.clickhouse;

import com.tracewayapp.traceway.config.ClickHouseStorage;
import com.tracewayapp.traceway.db.clickhouse.InsertStatement;
import com.tracewayapp.traceway.db.clickhouse.Partition;
import com.tracewayapp.traceway.models.telemetry.Endpoint;
import com.tracewayapp.traceway.repositories.telemetry.AttributeText;
import com.tracewayapp.traceway.repositories.telemetry.EndpointRepository;
import java.util.List;
import org.springframework.stereotype.Repository;

@Repository
@ClickHouseStorage
public class ClickHouseEndpointRepository implements EndpointRepository {
    private static final InsertStatement INSERT = InsertStatement.of("endpoints_v2", """
            id, project_id, endpoint, duration, recorded_at, status_code, body_size, client_ip, attributes, app_version, \
            server_name, trace_id, span_id, parent_span_id, is_stream, is_root""", Partition.daily("recorded_at"));

    private final ClickHouseInserts clickHouseInserts;

    ClickHouseEndpointRepository(ClickHouseInserts clickHouseInserts) {
        this.clickHouseInserts = clickHouseInserts;
    }

    @Override
    public void insert(List<Endpoint> endpoints) {
        clickHouseInserts.insert(INSERT, endpoints, e -> new Object[] {
            e.id(), e.projectId(), e.endpoint(), e.duration(), e.recordedAt(), e.statusCode(), e.bodySize(), e.clientIP(),
            AttributeText.json(e.attributes()), e.appVersion(), e.serverName(), e.traceId(), e.spanId(),
            e.parentSpanId(), e.isStream(), e.isRoot(),
        });
    }
}
