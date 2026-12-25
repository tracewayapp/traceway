package com.tracewayapp.traceway.models.setup;

import java.time.Instant;

/** A proposal as it is stored: {@code payload} is the plan, {@code result} the projects made from it, both as JSON. */
public record StoredSetupPlan(
        String id, int organizationId, String email, String payload, String status, String rejectReason, String result,
        Instant createdAt) {}
