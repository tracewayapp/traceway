package com.tracewayapp.traceway.dto.oncall;

import com.tracewayapp.traceway.json.RawJson;
import com.tracewayapp.traceway.util.Strings;
import com.tracewayapp.traceway.validation.MaxBytes;
import jakarta.validation.constraints.NotEmpty;
import org.jspecify.annotations.Nullable;

/** A policy to create, or what an existing one becomes. */
public record EscalationPolicyRequest(
        @NotEmpty(message = "A policy name is required.")
        @MaxBytes(value = 100, message = "The policy name can be at most 100 characters.")
        String name,
        @Nullable RawJson definition) {

    public EscalationPolicyRequest {
        name = Strings.trimSpace(name);
    }
}
