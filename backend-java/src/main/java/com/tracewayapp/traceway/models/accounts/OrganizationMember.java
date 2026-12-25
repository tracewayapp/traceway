package com.tracewayapp.traceway.models.accounts;

import java.time.Instant;

public record OrganizationMember(int id, String email, String name, String role, Instant createdAt) {}
