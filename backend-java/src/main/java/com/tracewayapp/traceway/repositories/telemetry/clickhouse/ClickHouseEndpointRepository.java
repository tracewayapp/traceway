package com.tracewayapp.traceway.repositories.telemetry.clickhouse;

import com.tracewayapp.traceway.config.ClickHouseStorage;
import com.tracewayapp.traceway.db.clickhouse.InsertStatement;
import com.tracewayapp.traceway.db.clickhouse.Partition;
import com.tracewayapp.traceway.models.telemetry.Endpoint;
import com.tracewayapp.traceway.repositories.telemetry.AttributeText;
import com.tracewayapp.traceway.repositories.telemetry.EndpointRepository;
import com.tracewayapp.traceway.repositories.telemetry.EndpointRows;
import java.util.List;
import java.util.UUID;
import org.jspecify.annotations.Nullable;
import org.springframework.stereotype.Repository;

@Repository
@ClickHouseStorage
public class ClickHouseEndpointRepository implements EndpointRepository {
    static final InsertStatement INSERT = InsertStatement.of("endpoints_v2", """
            id, project_id, endpoint, duration, recorded_at, status_code, body_size, client_ip, attributes, app_version, \
            server_name, trace_id, span_id, parent_span_id, is_stream, is_root""", Partition.daily("recorded_at"));

    private final ClickHouseInserts clickHouseInserts;
    private final BlockPool<NativeEndpointRows.Columns> blocks;

    ClickHouseEndpointRepository(ClickHouseInserts clickHouseInserts) {
        this.clickHouseInserts = clickHouseInserts;
        this.blocks = new BlockPool<>(INSERT, clickHouseInserts, NativeEndpointRows.Columns::new);
    }

    @Override
    public @Nullable EndpointRows newRows(UUID projectId) {
        NativeEndpointRows.Columns columns = blocks.take();
        return columns == null ? null : new NativeEndpointRows(blocks, columns, projectId);
    }

    @Override
    public void insert(List<Endpoint> endpoints) {
        clickHouseInserts.insert(INSERT, endpoints, ClickHouseEndpointRepository::values);
    }

    static Object[] values(Endpoint e) {
        return new Object[] {
            e.id(), e.projectId(), e.endpoint(), e.duration(), e.recordedAt(), e.statusCode(), e.bodySize(), e.clientIP(),
            AttributeText.json(e.attributes()), e.appVersion(), e.serverName(), e.traceId(), e.spanId(),
            e.parentSpanId(), e.isStream(), e.isRoot(),
        };
    }
}
