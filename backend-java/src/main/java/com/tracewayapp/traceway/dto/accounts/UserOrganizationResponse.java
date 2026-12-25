package com.tracewayapp.traceway.dto.accounts;

import com.tracewayapp.traceway.models.accounts.UserOrganization;
import java.util.List;

/** An organization of the signed-in user, with the role they have in it. */
public record UserOrganizationResponse(int id, String name, String role, String timezone) {
    public static UserOrganizationResponse of(UserOrganization organization) {
        return new UserOrganizationResponse(organization.id(), organization.name(), organization.role(), organization.timezone());
    }

    public static List<UserOrganizationResponse> listOf(List<UserOrganization> organizations) {
        return organizations.stream().map(UserOrganizationResponse::of).toList();
    }
}
