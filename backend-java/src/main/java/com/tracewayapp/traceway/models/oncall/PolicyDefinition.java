package com.tracewayapp.traceway.models.oncall;

import com.tracewayapp.traceway.json.OmitEmpty;
import java.util.List;
import java.util.Objects;

/** The JSON of {@code escalation_policies.definition} and of a page's snapshot. */
public record PolicyDefinition(int schemaVersion, List<PolicyStep> steps, int repeatCount, @OmitEmpty String urgency) {
    public PolicyDefinition {
        urgency = Objects.requireNonNullElse(urgency, "");
    }
}
