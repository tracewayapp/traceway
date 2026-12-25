package com.tracewayapp.traceway.dto.accounts;

import com.tracewayapp.traceway.models.accounts.MemberProjectRole;
import java.util.List;
import java.util.UUID;
import org.jspecify.annotations.Nullable;

/** What a member may do in the organization, and in each of its projects. */
public record MemberProjectRolesResponse(String orgRole, List<ProjectRole> projectRoles) {
    /** @param role null when nothing is set for the project and the role in the organization counts */
    public record ProjectRole(UUID projectId, String name, String framework, @Nullable String role) {}

    public static MemberProjectRolesResponse of(String organizationRole, List<MemberProjectRole> roles) {
        return new MemberProjectRolesResponse(organizationRole, roles.stream()
                .map(it -> new ProjectRole(it.projectId(), it.name(), it.framework(), it.role())).toList());
    }
}
