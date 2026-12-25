package com.tracewayapp.traceway.dto.accounts;

import com.tracewayapp.traceway.models.accounts.Organization;
import java.time.Instant;

public record OrganizationResponse(int id, String name, String timezone, Instant createdAt) {
    public static OrganizationResponse of(Organization organization) {
        return new OrganizationResponse(organization.id(), organization.name(), organization.timezone(),
                organization.createdAt());
    }
}
