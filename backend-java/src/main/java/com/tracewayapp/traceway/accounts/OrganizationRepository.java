package com.tracewayapp.traceway.accounts;

import com.tracewayapp.traceway.accounts.Models.AgentGrantOrganization;
import com.tracewayapp.traceway.accounts.Models.Organization;
import com.tracewayapp.traceway.accounts.Models.OrganizationMember;
import com.tracewayapp.traceway.accounts.Models.UserOrganization;
import com.tracewayapp.traceway.db.Repositories;
import org.jdbi.v3.core.Handle;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

/** {@code transactional.OrganizationRepository}. */
public interface OrganizationRepository {
    static OrganizationRepository get() {
        return Repositories.get(OrganizationRepository.class);
    }

    Organization create(Handle tx, String name, String timezone);

    boolean hasOrganizations(Handle tx);

    Optional<Organization> findFirst(Handle tx);

    Optional<Organization> findByName(Handle tx, String name);

    Optional<Organization> findById(Handle tx, int id);

    void addUser(Handle tx, int organizationId, int userId, String role);

    /** The user's role in the organization, {@code ""} when not a member. */
    String getUserRole(Handle tx, int organizationId, int userId);

    int countMembers(Handle tx, int organizationId);

    List<OrganizationMember> getMembersWithDetails(Handle tx, int organizationId);

    void updateUserRole(Handle tx, int organizationId, int userId, String role);

    void removeUser(Handle tx, int organizationId, int userId);

    boolean isUserMember(Handle tx, int organizationId, int userId);

    boolean isUserMemberByEmail(Handle tx, int organizationId, String email);

    List<UserOrganization> findByUserIdWithRoles(Handle tx, int userId);

    List<AgentGrantOrganization> findAgentGrantOrganizations(Handle tx, int userId);

    void updateTimezone(Handle tx, int organizationId, String timezone);

    boolean getAgentWriteEnabled(Handle tx, int organizationId);

    void setAgentWriteEnabled(Handle tx, int organizationId, boolean enabled);

    /** The organization owning the project and its agent-write opt-in, when the user is a member. */
    Optional<AgentWritePolicy> agentWritePolicyForProject(Handle tx, UUID projectId, int userId);

    record AgentWritePolicy(int organizationId, boolean enabled) {}
}
