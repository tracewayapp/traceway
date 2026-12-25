package com.tracewayapp.traceway.models.authserver;

import java.time.Instant;

/** A coding agent, MCP client or CLI that can still refresh its access token. */
public record AgentConnection(String id, String clientId, String clientName, String scope, Instant lastActiveAt) {}
