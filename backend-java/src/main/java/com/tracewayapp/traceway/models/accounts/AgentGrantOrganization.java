package com.tracewayapp.traceway.models.accounts;

public record AgentGrantOrganization(int id, String name, String role, boolean agentWriteEnabled, int projectCount) {}
