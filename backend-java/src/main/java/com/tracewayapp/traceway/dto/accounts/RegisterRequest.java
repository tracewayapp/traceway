package com.tracewayapp.traceway.dto.accounts;

import com.tracewayapp.traceway.models.accounts.NewOrganization;
import com.tracewayapp.traceway.validation.Characters;
import com.tracewayapp.traceway.validation.EmailAddress;
import jakarta.validation.constraints.NotEmpty;

/** A new account, its organization and, unless {@code projectName} and {@code framework} are empty, its first project. */
public record RegisterRequest(@NotEmpty @EmailAddress String email, @NotEmpty String name, @Characters(min = 8) String password,
        @NotEmpty String organizationName, @NotEmpty String timezone, String projectName, String framework, String captchaToken) {

    public NewOrganization organization() {
        return new NewOrganization(organizationName, timezone, projectName, framework);
    }
}
