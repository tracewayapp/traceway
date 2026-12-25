package com.tracewayapp.traceway.models.oncall;

import java.time.Instant;
import java.util.UUID;

public record ProjectTeam(int id, UUID projectId, int teamId, Instant createdAt) {}
