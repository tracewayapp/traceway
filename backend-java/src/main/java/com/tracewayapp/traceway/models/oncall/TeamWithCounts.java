package com.tracewayapp.traceway.models.oncall;

import java.time.Instant;

public record TeamWithCounts(int id, int organizationId, String name, String description, Instant createdAt,
                             Instant updatedAt, int memberCount, int projectCount, int scheduleCount) {}
