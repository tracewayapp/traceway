package com.tracewayapp.traceway.models.oncall;

import java.time.Instant;

public record TeamMember(int id, int teamId, int userId, int position, Instant createdAt) {}
