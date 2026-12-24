package com.tracewayapp.traceway.accounts;

import com.tracewayapp.traceway.accounts.Models.Organization;
import com.tracewayapp.traceway.accounts.Models.User;
import com.tracewayapp.traceway.accounts.Models.UserOrganization;
import com.tracewayapp.traceway.auth.AuthContext;
import com.tracewayapp.traceway.config.Config;
import com.tracewayapp.traceway.db.Db;
import com.tracewayapp.traceway.http.Ctx;
import com.tracewayapp.traceway.http.binding.Binder;
import com.tracewayapp.traceway.http.binding.OneOf;
import com.tracewayapp.traceway.http.binding.Required;
import com.tracewayapp.traceway.json.GoJson;
import com.tracewayapp.traceway.middleware.Bodies;
import com.tracewayapp.traceway.projects.ProjectHooks;
import com.tracewayapp.traceway.projects.ProjectRepository;
import com.tracewayapp.traceway.util.GoFormat;
import com.tracewayapp.traceway.util.GoTime;
import com.tracewayapp.traceway.util.Pagination;
import jakarta.inject.Inject;
import jakarta.inject.Singleton;
import org.jdbi.v3.core.Handle;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

/** {@code organization.controller.go} and {@code member.controller.go}. */
@Singleton
public final class OrganizationController {


    private final OrganizationRepository organizationRepository;
    private final InvitationRepository invitationRepository;
    private final AgentWriteEventRepository agentWriteEventRepository;
    private final Config config;
    private final AccountHooks accountHooks;
    private final UserRepository userRepository;
    private final ProjectUserRoleRepository projectUserRoleRepository;
    private final ProjectRepository projectRepository;
    private final Db db;

    @Inject
    OrganizationController(OrganizationRepository organizationRepository, InvitationRepository invitationRepository,
            AgentWriteEventRepository agentWriteEventRepository, Config config, AccountHooks accountHooks,
            UserRepository userRepository, ProjectUserRoleRepository projectUserRoleRepository,
            ProjectRepository projectRepository, Db db) {
        this.organizationRepository = organizationRepository;
        this.invitationRepository = invitationRepository;
        this.agentWriteEventRepository = agentWriteEventRepository;
        this.config = config;
        this.accountHooks = accountHooks;
        this.userRepository = userRepository;
        this.projectUserRoleRepository = projectUserRoleRepository;
        this.projectRepository = projectRepository;
        this.db = db;
    }

    public record UpdateSettingsRequest(@Required String timezone) {}

    public record CreateOrganizationRequest(@Required String name, String timezone) {}

    public record UpdateAgentAccessRequest(Boolean agentWriteEnabled) {}

    public record UpdateMemberRoleRequest(@Required @OneOf({"admin", "user", "readonly"}) String role) {}

    public record UpdateProjectRoleRequest(@Required @OneOf({"default", "user", "readonly"}) String role) {}

    public void getSettings(Ctx c) {
        int organizationId = AuthContext.organizationId(c);
        String role = AuthContext.userOrgRole(c);
        Map<String, Object> out = db.transaction(tx -> {
            Organization org = organizationRepository.findById(tx, organizationId).orElse(null);
            if (org == null) {
                return null;
            }
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("organization", org);
            m.put("members", organizationRepository.getMembersWithDetails(tx, organizationId));
            m.put("invitations", invitationRepository.findByOrganization(tx, organizationId));
            m.put("userRole", role);
            m.put("agentWriteEnabled", organizationRepository.getAgentWriteEnabled(tx, organizationId));
            return m;
        });
        if (out == null) {
            c.json(404, GoJson.error("Organization not found"));
            return;
        }
        var node = GoJson.object();
        out.forEach((k, v) -> node.set(k, GoJson.MAPPER.valueToTree(v)));
        c.json(200, node);
    }

    public void updateAgentAccess(Ctx c) {
        int organizationId = AuthContext.organizationId(c);
        UpdateAgentAccessRequest req;
        try {
            req = c.bindJson(UpdateAgentAccessRequest.class);
        } catch (Binder.BindException e) {
            Bodies.rejectBindError(c, e, "Invalid request");
            return;
        }
        if (req.agentWriteEnabled() == null) {
            c.json(422, GoJson.error("agentWriteEnabled is required"));
            return;
        }
        organizationRepository.setAgentWriteEnabled(Db.tx(c), organizationId, req.agentWriteEnabled());
        c.json(200, GoJson.h("agentWriteEnabled", req.agentWriteEnabled()));
    }

    public void agentActivity(Ctx c) {
        int organizationId = AuthContext.organizationId(c);
        Pagination.Params p = Pagination.fromQuery(c);
        var page = agentWriteEventRepository.listByOrganization(Db.tx(c), organizationId, p.page(), p.pageSize());
        c.json(200, new Pagination.Response<>(page.events(), Pagination.of(p.page(), p.pageSize(), page.total())));
    }

    public void getMembers(Ctx c) {
        int organizationId = AuthContext.organizationId(c);
        c.json(200, db.transaction(tx -> organizationRepository.getMembersWithDetails(tx, organizationId)));
    }

    public void updateSettings(Ctx c) {
        int organizationId = AuthContext.organizationId(c);
        UpdateSettingsRequest req;
        try {
            req = c.bindJson(UpdateSettingsRequest.class);
        } catch (Binder.BindException e) {
            Bodies.rejectBindError(c, e, "Invalid request");
            return;
        }
        if (GoTime.loadLocation(req.timezone()) == null) {
            c.json(400, GoJson.error("Invalid timezone"));
            return;
        }
        organizationRepository.updateTimezone(Db.tx(c), organizationId, req.timezone());
        c.json(200, GoJson.h("timezone", req.timezone()));
    }

    public void create(Ctx c) throws Exception {
        CreateOrganizationRequest request;
        try {
            request = c.bindJson(CreateOrganizationRequest.class);
        } catch (Binder.BindException e) {
            Bodies.rejectBindError(c, e, "Organization name is required");
            return;
        }
        String name = request.name().strip();
        int n = name.codePointCount(0, name.length());
        if (n < 1 || n > 100) {
            c.json(422, GoJson.error("Organization name must be between 1 and 100 characters"));
            return;
        }
        String timezone = request.timezone().strip();
        if (timezone.isEmpty()) {
            timezone = "UTC";
        }
        String problem = GoTime.timezoneProblem(timezone);
        if (problem != null) {
            c.json(422, GoJson.error(problem));
            return;
        }
        int userId = AuthContext.userId(c);
        Handle tx = Db.tx(c);
        if (!config.cloudMode() && organizationRepository.hasOrganizations(tx)) {
            c.json(422, GoJson.error("This instance already has an organization. Ask an administrator to invite you to it."));
            return;
        }
        if (accountHooks.organizationLimit != null) {
            try {
                accountHooks.organizationLimit.check(tx, userId);
            } catch (ProjectHooks.LimitExceededException e) {
                c.json(422, GoJson.error(e.getMessage()));
                return;
            }
        }
        User user = userRepository.findById(tx, userId).orElse(null);
        if (user == null) {
            c.abortWithError(500, new IllegalStateException("authenticated user " + userId + " not found"));
            return;
        }
        Organization org = organizationRepository.create(tx, name, timezone);
        organizationRepository.addUser(tx, org.id(), user.id(), "owner");
        accountHooks.runPostRegistration(c, tx, org, user);
        c.json(201, new UserOrganization(org.id(), org.name(), "owner", org.timezone()));
    }

    // ---- members -------------------------------------------------------------------------------------------

    public void updateRole(Ctx c) {
        Handle tx = Db.tx(c);
        int organizationId = AuthContext.organizationId(c);
        int currentUserId = AuthContext.userId(c);
        String currentRole = AuthContext.userOrgRole(c);
        Integer target = GoFormat.atoi(c.param("userId"));
        if (target == null) {
            c.json(400, GoJson.error("Invalid user ID"));
            return;
        }
        UpdateMemberRoleRequest request;
        try {
            request = c.bindJson(UpdateMemberRoleRequest.class);
        } catch (Binder.BindException e) {
            Bodies.rejectBindError(c, e, "Invalid request body");
            return;
        }
        String targetRole = organizationRepository.getUserRole(tx, organizationId, target);
        if (targetRole.isEmpty()) {
            c.json(404, GoJson.error("User is not a member of this organization"));
            return;
        }
        if (targetRole.equals("owner")) {
            c.json(403, GoJson.error("Cannot change the owner's role"));
            return;
        }
        if (targetRole.equals(currentRole)) {
            c.json(403, GoJson.error("Only owners can change another admin's role"));
            return;
        }
        if (request.role().equals("admin") && !currentRole.equals("owner")) {
            c.json(403, GoJson.error("Only owners can promote members to admin"));
            return;
        }
        if (target == currentUserId) {
            c.json(403, GoJson.error("Cannot change your own role"));
            return;
        }
        organizationRepository.updateUserRole(tx, organizationId, target, request.role());
        c.json(200, GoJson.h("message", "Role updated"));
    }

    public void removeMember(Ctx c) throws Exception {
        Handle tx = Db.tx(c);
        int organizationId = AuthContext.organizationId(c);
        int currentUserId = AuthContext.userId(c);
        Integer target = GoFormat.atoi(c.param("userId"));
        if (target == null) {
            c.json(400, GoJson.error("Invalid user ID"));
            return;
        }
        if (target == currentUserId) {
            c.json(403, GoJson.error("Cannot remove yourself from the organization"));
            return;
        }
        String currentRole = AuthContext.userOrgRole(c);
        String targetRole = organizationRepository.getUserRole(tx, organizationId, target);
        if (targetRole.isEmpty()) {
            c.json(404, GoJson.error("User is not a member of this organization"));
            return;
        }
        if (targetRole.equals("owner")) {
            c.json(403, GoJson.error("Cannot remove the owner from the organization"));
            return;
        }
        if (targetRole.equals(currentRole)) {
            c.json(403, GoJson.error("Cannot remove a member with the same role"));
            return;
        }
        organizationRepository.removeUser(tx, organizationId, target);
        projectUserRoleRepository.deleteByOrganizationAndUser(tx, organizationId, target);
        tx.createUpdate("DELETE FROM team_members WHERE user_id = :user_id AND team_id IN (SELECT id FROM teams WHERE organization_id = :org_id)")
                .bind("user_id", target).bind("org_id", organizationId).execute();
        for (AccountHooks.MemberRemoved hook : accountHooks.memberRemoved) {
            hook.run(tx, organizationId, target);
        }
        c.json(200, GoJson.h("message", "Member removed"));
    }

    public void getProjectRoles(Ctx c) {
        Handle tx = Db.tx(c);
        int organizationId = AuthContext.organizationId(c);
        Integer target = GoFormat.atoi(c.param("userId"));
        if (target == null) {
            c.json(400, GoJson.error("Invalid user ID"));
            return;
        }
        String orgRole = organizationRepository.getUserRole(tx, organizationId, target);
        if (orgRole.isEmpty()) {
            c.json(404, GoJson.error("User is not a member of this organization"));
            return;
        }
        c.json(200, GoJson.h("orgRole", orgRole,
                "projectRoles", projectUserRoleRepository.findByOrganizationAndUser(tx, organizationId, target)));
    }

    public void updateProjectRole(Ctx c) {
        Handle tx = Db.tx(c);
        int organizationId = AuthContext.organizationId(c);
        Integer target = GoFormat.atoi(c.param("userId"));
        if (target == null) {
            c.json(400, GoJson.error("Invalid user ID"));
            return;
        }
        UUID projectId = com.tracewayapp.traceway.util.Uuids.parse(c.param("projectId"));
        if (projectId == null) {
            c.json(400, GoJson.error("Invalid project ID"));
            return;
        }
        UpdateProjectRoleRequest request;
        try {
            request = c.bindJson(UpdateProjectRoleRequest.class);
        } catch (Binder.BindException e) {
            Bodies.rejectBindError(c, e, "Invalid request body");
            return;
        }
        var project = projectRepository.findById(tx, projectId).orElse(null);
        if (project == null || project.organizationId() == null || project.organizationId() != organizationId) {
            c.json(404, GoJson.error("Project not found in this organization"));
            return;
        }
        String targetRole = organizationRepository.getUserRole(tx, organizationId, target);
        if (targetRole.isEmpty()) {
            c.json(404, GoJson.error("User is not a member of this organization"));
            return;
        }
        if (request.role().equals("default")) {
            projectUserRoleRepository.delete(tx, projectId, target);
        } else {
            if (targetRole.equals("owner") || targetRole.equals("admin")) {
                c.json(422, GoJson.error("Owners and admins always have full access to every project"));
                return;
            }
            projectUserRoleRepository.upsert(tx, projectId, target, request.role());
        }
        c.json(200, GoJson.h("message", "Project role updated"));
    }
}
