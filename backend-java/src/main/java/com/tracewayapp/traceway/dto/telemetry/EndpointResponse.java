package com.tracewayapp.traceway.dto.telemetry;

import com.tracewayapp.traceway.json.OmitEmpty;
import com.tracewayapp.traceway.models.telemetry.Endpoint;
import java.time.Instant;
import java.util.Map;
import java.util.UUID;
import org.jspecify.annotations.Nullable;

/** One request an endpoint answered; {@code duration} is in nanoseconds. */
public record EndpointResponse(UUID id, UUID projectId, String endpoint, long duration, Instant recordedAt, int statusCode,
        int bodySize, String clientIP, @Nullable Map<String, String> attributes, String appVersion, String serverName,
        String traceId, String spanId, @OmitEmpty String parentSpanId, boolean isStream, boolean isRoot) {

    public static EndpointResponse of(Endpoint endpoint) {
        return new EndpointResponse(endpoint.id(), endpoint.projectId(), endpoint.endpoint(), endpoint.duration(),
                endpoint.recordedAt(), endpoint.statusCode(), endpoint.bodySize(), endpoint.clientIP(), endpoint.attributes(),
                endpoint.appVersion(), endpoint.serverName(), endpoint.traceId(), endpoint.spanId(), endpoint.parentSpanId(),
                endpoint.isStream(), endpoint.isRoot());
    }
}
