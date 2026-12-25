package com.tracewayapp.traceway.dto.oncall;

import com.tracewayapp.traceway.json.RawJson;
import com.tracewayapp.traceway.models.oncall.EscalationPolicy;
import java.time.Instant;
import org.jspecify.annotations.Nullable;

/** Whom a page goes to, step by step, until somebody takes it. */
public record EscalationPolicyResponse(int id, int organizationId, String name, RawJson definition, @Nullable Integer createdBy,
        Instant createdAt, Instant updatedAt) {

    public static EscalationPolicyResponse of(EscalationPolicy policy) {
        return new EscalationPolicyResponse(policy.id(), policy.organizationId(), policy.name(), policy.definition(),
                policy.createdBy(), policy.createdAt(), policy.updatedAt());
    }
}
