package com.tracewayapp.traceway.models.accounts;

import java.util.UUID;

public record MemberProjectRole(UUID projectId, String name, String framework, String role) {}
