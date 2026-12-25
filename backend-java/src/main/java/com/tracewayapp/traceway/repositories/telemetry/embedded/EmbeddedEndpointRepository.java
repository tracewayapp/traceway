package com.tracewayapp.traceway.repositories.telemetry.embedded;

import com.tracewayapp.traceway.config.EmbeddedStorage;
import com.tracewayapp.traceway.models.telemetry.Endpoint;
import com.tracewayapp.traceway.repositories.telemetry.AttributeText;
import com.tracewayapp.traceway.repositories.telemetry.EndpointRepository;
import java.util.List;
import org.springframework.stereotype.Repository;

@Repository
@EmbeddedStorage
class EmbeddedEndpointRepository implements EndpointRepository {
    private static final TableRows<Endpoint> ENDPOINTS = new TableRows<>("endpoints_v2", """
            id, project_id, endpoint, duration, recorded_at, status_code, body_size, client_ip, attributes, app_version, \
            server_name, trace_id, span_id, parent_span_id, is_stream, is_root""", e -> new Object[] {
                e.id(), e.projectId(), e.endpoint(), e.duration(), e.recordedAt(), e.statusCode(), e.bodySize(), e.clientIP(),
                AttributeText.json(e.attributes()), e.appVersion(), e.serverName(), e.traceId(), e.spanId(), e.parentSpanId(),
                e.isStream(), e.isRoot()});

    private final RowWriter writer;

    EmbeddedEndpointRepository(RowWriter writer) {
        this.writer = writer;
    }

    @Override
    public void insert(List<Endpoint> endpoints) {
        writer.write(ENDPOINTS, endpoints);
    }
}
