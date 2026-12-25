package com.tracewayapp.traceway.dto.authserver;

import com.tracewayapp.traceway.models.authserver.AgentConnection;
import java.time.Instant;

/** A login of an agent, an MCP client or the CLI. */
public record AgentConnectionResponse(String id, String clientId, String clientName, String scope, Instant lastActiveAt) {
    public static AgentConnectionResponse of(AgentConnection connection) {
        return new AgentConnectionResponse(connection.id(), connection.clientId(), connection.clientName(), connection.scope(),
                connection.lastActiveAt());
    }
}
