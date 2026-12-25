package com.tracewayapp.traceway.dto.setup;

import com.tracewayapp.traceway.dto.projects.BatchProjectResponse;
import com.tracewayapp.traceway.json.OmitEmpty;
import java.time.Instant;
import java.util.List;

/**
 * A proposal of a setup agent.
 *
 * @param projects what an approved one stands for
 */
public record SetupDraft(String id, String status, SetupPlan payload, Instant createdAt, String requestedByEmail,
        @OmitEmpty String rejectReason, String backendUrl, @OmitEmpty List<BatchProjectResponse> projects) {}
