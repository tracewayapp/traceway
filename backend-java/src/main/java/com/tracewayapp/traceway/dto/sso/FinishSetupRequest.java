package com.tracewayapp.traceway.dto.sso;

import com.tracewayapp.traceway.models.accounts.NewOrganization;
import jakarta.validation.constraints.NotEmpty;

/** The organization of an account that signed in without one and, unless the last two are empty, its first project. */
public record FinishSetupRequest(@NotEmpty String organizationName, @NotEmpty String timezone, String projectName,
        String framework) {

    public NewOrganization organization() {
        return new NewOrganization(organizationName, timezone, projectName, framework);
    }
}
