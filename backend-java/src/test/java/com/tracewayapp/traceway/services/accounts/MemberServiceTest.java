package com.tracewayapp.traceway.services.accounts;

import com.tracewayapp.traceway.error.ApiException;
import com.tracewayapp.traceway.repositories.transactional.OrganizationRepository;
import com.tracewayapp.traceway.repositories.transactional.ProjectRepository;
import com.tracewayapp.traceway.repositories.transactional.UserRepository;
import com.tracewayapp.traceway.services.notifications.ClosesDatabases;
import com.tracewayapp.traceway.services.notifications.TestServer;
import java.nio.file.Path;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.function.Executable;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

@ExtendWith(ClosesDatabases.class)
class MemberServiceTest {
    private TestServer server;
    private MemberService members;
    private int owner;
    private int admin;

    @BeforeEach
    void start(@TempDir Path directory) throws Exception {
        server = new TestServer(directory, Map.of());
        members = server.parts.get(MemberService.class);
        owner = member("owner@example.com", "owner");
        admin = member("admin@example.com", "admin");
    }

    private int member(String email, String role) {
        int id = server.parts.get(UserRepository.class).create(email, email, "x").id();
        server.parts.get(OrganizationRepository.class).addUser(server.organization, id, role);
        return id;
    }

    private String role(int userId) {
        return members.roleOf(server.organization, userId);
    }

    private static void refused(int status, String message, Executable call) {
        ApiException refusal = assertThrows(ApiException.class, call);
        assertEquals(status, refusal.status());
        assertEquals(message, refusal.getMessage());
    }

    @Test
    void anAdminCannotTouchOwnersAndAdmins() {
        int other = member("other@example.com", "admin");
        refused(403, "Cannot change the owner's role", () -> members.setRole(server.organization, admin, owner, "user"));
        refused(403, "Only owners can change another admin's role",
                () -> members.setRole(server.organization, admin, other, "user"));
        refused(403, "Only owners can promote members to admin",
                () -> members.setRole(server.organization, admin, server.bob, "admin"));
        refused(403, "Cannot remove the owner from the organization", () -> members.remove(server.organization, admin, owner));
        refused(403, "Cannot remove a member with the same role", () -> members.remove(server.organization, admin, other));
        refused(403, "Cannot remove yourself from the organization", () -> members.remove(server.organization, admin, admin));
        refused(404, "User is not a member of this organization",
                () -> members.setRole(server.organization, admin, 999, "user"));

        members.setRole(server.organization, admin, server.bob, "readonly");
        members.setRole(server.organization, owner, other, "user");
        assertEquals("readonly", role(server.bob));
        assertEquals("user", role(other));
    }

    @Test
    void whoLeavesTakesNoProjectRoleAlong() {
        members.setProjectRole(server.organization, server.bob, server.project, "readonly");
        ProjectRepository projects = server.parts.get(ProjectRepository.class);
        assertEquals("readonly", projects.getEffectiveRole(server.project, server.bob));

        members.remove(server.organization, admin, server.bob);
        assertEquals("", role(server.bob));
        server.parts.get(OrganizationRepository.class).addUser(server.organization, server.bob, "user");
        assertEquals("user", projects.getEffectiveRole(server.project, server.bob));
    }

    @Test
    void onlyMembersWithoutFullAccessGetARoleInAProject() {
        refused(422, "Owners and admins always have full access to every project",
                () -> members.setProjectRole(server.organization, admin, server.project, "readonly"));
        members.setProjectRole(server.organization, admin, server.project, "default");
        refused(404, "Project not found in this organization",
                () -> members.setProjectRole(server.organization + 1, server.bob, server.project, "user"));
    }
}
