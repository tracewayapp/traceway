package com.tracewayapp.traceway.services.accounts;

import com.tracewayapp.traceway.dto.accounts.MemberProjectRolesResponse;
import com.tracewayapp.traceway.error.ApiException;
import com.tracewayapp.traceway.models.accounts.OrganizationMember;
import com.tracewayapp.traceway.models.projects.Project;
import com.tracewayapp.traceway.repositories.transactional.OrganizationRepository;
import com.tracewayapp.traceway.repositories.transactional.ProjectRepository;
import com.tracewayapp.traceway.repositories.transactional.ProjectUserRoleRepository;
import com.tracewayapp.traceway.services.oncall.OncallService;
import java.util.List;
import java.util.UUID;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** The members of an organization, and what each may do in it and in its projects. */
@Service
public class MemberService {
    private static final String PROJECT_DEFAULT = "default";

    private final OrganizationRepository organizationRepository;
    private final ProjectRepository projectRepository;
    private final ProjectUserRoleRepository projectUserRoleRepository;
    private final OncallService oncallService;

    MemberService(OrganizationRepository organizationRepository, ProjectRepository projectRepository,
            ProjectUserRoleRepository projectUserRoleRepository, OncallService oncallService) {
        this.organizationRepository = organizationRepository;
        this.projectRepository = projectRepository;
        this.projectUserRoleRepository = projectUserRoleRepository;
        this.oncallService = oncallService;
    }

    public List<OrganizationMember> list(int organizationId) {
        return organizationRepository.getMembersWithDetails(organizationId);
    }

    public String roleOf(int organizationId, int userId) {
        return organizationRepository.getUserRole(organizationId, userId);
    }

    private String requireRole(int organizationId, int memberId) {
        String role = roleOf(organizationId, memberId);
        if (role.isEmpty()) {
            throw ApiException.notFound("User is not a member of this organization");
        }
        return role;
    }

    @Transactional
    public void setRole(int organizationId, int callerId, int memberId, String role) {
        String current = requireRole(organizationId, memberId);
        String callerRole = roleOf(organizationId, callerId);
        if (current.equals(OrganizationRoles.OWNER)) {
            throw ApiException.forbidden("Cannot change the owner's role");
        }
        if (current.equals(callerRole)) {
            throw ApiException.forbidden("Only owners can change another admin's role");
        }
        if (role.equals(OrganizationRoles.ADMIN) && !callerRole.equals(OrganizationRoles.OWNER)) {
            throw ApiException.forbidden("Only owners can promote members to admin");
        }
        organizationRepository.updateUserRole(organizationId, memberId, role);
    }

    @Transactional
    public void remove(int organizationId, int callerId, int memberId) {
        if (memberId == callerId) {
            throw ApiException.forbidden("Cannot remove yourself from the organization");
        }
        String role = requireRole(organizationId, memberId);
        if (role.equals(OrganizationRoles.OWNER)) {
            throw ApiException.forbidden("Cannot remove the owner from the organization");
        }
        if (role.equals(roleOf(organizationId, callerId))) {
            throw ApiException.forbidden("Cannot remove a member with the same role");
        }
        organizationRepository.removeUser(organizationId, memberId);
        projectUserRoleRepository.deleteByOrganizationAndUser(organizationId, memberId);
        oncallService.removeMember(organizationId, memberId);
    }

    @Transactional
    public MemberProjectRolesResponse projectRoles(int organizationId, int memberId) {
        String role = requireRole(organizationId, memberId);
        return MemberProjectRolesResponse.of(role, projectUserRoleRepository.findByOrganizationAndUser(organizationId, memberId));
    }

    /** @param role {@code default} to go by the role in the organization again */
    @Transactional
    public void setProjectRole(int organizationId, int memberId, UUID projectId, String role) {
        Integer owner = projectRepository.findById(projectId).map(Project::organizationId).orElse(null);
        if (owner == null || owner != organizationId) {
            throw ApiException.notFound("Project not found in this organization");
        }
        String organizationRole = requireRole(organizationId, memberId);
        if (role.equals(PROJECT_DEFAULT)) {
            projectUserRoleRepository.delete(projectId, memberId);
            return;
        }
        if (organizationRole.equals(OrganizationRoles.OWNER) || organizationRole.equals(OrganizationRoles.ADMIN)) {
            throw ApiException.invalid("Owners and admins always have full access to every project");
        }
        projectUserRoleRepository.upsert(projectId, memberId, role);
    }
}
