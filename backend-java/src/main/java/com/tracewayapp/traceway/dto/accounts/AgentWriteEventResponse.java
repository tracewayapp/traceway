package com.tracewayapp.traceway.dto.accounts;

import com.tracewayapp.traceway.models.accounts.AgentWriteEvent;
import java.time.Instant;

/** Something an agent changed, or was refused, and with whose credential. */
public record AgentWriteEventResponse(String id, int organizationId, String projectId, String projectName, int userId,
        String userEmail, String credentialKind, String credentialRef, String credentialName, String method, String route,
        String path, int statusCode, Instant createdAt) {

    public static AgentWriteEventResponse of(AgentWriteEvent event) {
        return new AgentWriteEventResponse(event.id(), event.organizationId(), event.projectId(), event.projectName(),
                event.userId(), event.userEmail(), event.credentialKind(), event.credentialRef(), event.credentialName(),
                event.method(), event.route(), event.path(), event.statusCode(), event.createdAt());
    }
}
