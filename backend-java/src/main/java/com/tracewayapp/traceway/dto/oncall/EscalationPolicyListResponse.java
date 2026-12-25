package com.tracewayapp.traceway.dto.oncall;

import com.tracewayapp.traceway.models.oncall.EscalationPolicy;
import java.util.List;

/** The escalation policies of an organization, by name. */
public record EscalationPolicyListResponse(List<EscalationPolicyResponse> policies) {
    public static EscalationPolicyListResponse of(List<EscalationPolicy> policies) {
        return new EscalationPolicyListResponse(policies.stream().map(EscalationPolicyResponse::of).toList());
    }
}
