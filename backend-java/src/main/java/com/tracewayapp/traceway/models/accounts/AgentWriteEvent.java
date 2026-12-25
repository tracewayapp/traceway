package com.tracewayapp.traceway.models.accounts;

import java.time.Instant;

/** A change an agent made or tried to make: the audit log of an organization. */
public record AgentWriteEvent(String id, int organizationId, String projectId, String projectName, int userId, String userEmail,
        String credentialKind, String credentialRef, String credentialName, String method, String route, String path,
        int statusCode, Instant createdAt) {}
