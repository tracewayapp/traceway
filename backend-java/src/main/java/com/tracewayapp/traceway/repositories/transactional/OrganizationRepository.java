package com.tracewayapp.traceway.repositories.transactional;

import com.tracewayapp.traceway.models.accounts.AgentGrantOrganization;
import com.tracewayapp.traceway.models.accounts.Organization;
import com.tracewayapp.traceway.models.accounts.OrganizationMember;
import com.tracewayapp.traceway.models.accounts.UserOrganization;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/** SQLite and PostgreSQL. */
@Repository
public class OrganizationRepository {
    private static final String SELECT = "SELECT id, name, timezone, created_at FROM organizations";

    /** @param enabled whether the organization lets agents change anything */
    public record AgentWritePolicy(int organizationId, boolean enabled) {}

    private final JdbcClient jdbc;

    OrganizationRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    public Organization create(String name, String timezone) {
        Instant now = Instant.now();
        int id = jdbc.sql("""
                        INSERT INTO organizations (name, timezone, created_at)
                        VALUES (:name, :timezone, :created_at)
                        RETURNING id""")
                .param("name", name).param("timezone", timezone).param("created_at", now).query(Integer.class).single();
        return new Organization(id, name, timezone, now);
    }

    public boolean hasOrganizations() {
        return jdbc.sql("SELECT COUNT(*) FROM organizations").query(Integer.class).single() > 0;
    }

    public Optional<Organization> findFirst() {
        return jdbc.sql(SELECT + " ORDER BY created_at ASC LIMIT 1")
                .query(Organization.class).optional();
    }

    public Optional<Organization> findByName(String name) {
        return jdbc.sql(SELECT + " WHERE name = :name LIMIT 1")
                .param("name", name).query(Organization.class).optional();
    }

    public Optional<Organization> findById(int id) {
        return jdbc.sql(SELECT + " WHERE id = :id")
                .param("id", id).query(Organization.class).optional();
    }

    public void addUser(int organizationId, int userId, String role) {
        jdbc.sql("""
                        INSERT INTO organization_users (user_id, organization_id, role, created_at)
                        VALUES (:user_id, :org_id, :role, :created_at)""")
                .param("user_id", userId).param("org_id", organizationId).param("role", role)
                .param("created_at", Instant.now()).update();
    }

    /** The user's role in the organization, {@code ""} when not a member. */
    public String getUserRole(int organizationId, int userId) {
        return jdbc.sql("SELECT role FROM organization_users WHERE organization_id = :org_id AND user_id = :user_id")
                .param("org_id", organizationId).param("user_id", userId)
                .query(String.class).optional().orElse("");
    }

    public int countMembers(int organizationId) {
        return jdbc.sql("SELECT COUNT(*) FROM organization_users WHERE organization_id = :org_id")
                .param("org_id", organizationId).query(Integer.class).single();
    }

    public List<OrganizationMember> getMembersWithDetails(int organizationId) {
        return jdbc.sql("""
                        SELECT u.id, u.email, u.name, ou.role, ou.created_at
                        FROM users u
                        JOIN organization_users ou ON u.id = ou.user_id
                        WHERE ou.organization_id = :org_id
                        ORDER BY ou.created_at ASC""")
                .param("org_id", organizationId).query(OrganizationMember.class).list();
    }

    public void updateUserRole(int organizationId, int userId, String role) {
        jdbc.sql("UPDATE organization_users SET role = :role WHERE organization_id = :org_id AND user_id = :user_id")
                .param("role", role).param("org_id", organizationId).param("user_id", userId).update();
    }

    public void removeUser(int organizationId, int userId) {
        jdbc.sql("DELETE FROM organization_users WHERE organization_id = :org_id AND user_id = :user_id")
                .param("org_id", organizationId).param("user_id", userId).update();
    }

    public boolean isUserMember(int organizationId, int userId) {
        return !getUserRole(organizationId, userId).isEmpty();
    }

    public boolean isUserMemberByEmail(int organizationId, String email) {
        return jdbc.sql("""
                        SELECT COUNT(*)
                        FROM organization_users ou
                        JOIN users u ON u.id = ou.user_id
                        WHERE ou.organization_id = :org_id AND u.email = :email""")
                .param("org_id", organizationId).param("email", email).query(Integer.class).single() > 0;
    }

    public List<UserOrganization> findByUserIdWithRoles(int userId) {
        return jdbc.sql("""
                        SELECT o.id, o.name, ou.role, o.timezone
                        FROM organizations o
                        INNER JOIN organization_users ou ON o.id = ou.organization_id
                        WHERE ou.user_id = :user_id
                        ORDER BY o.created_at ASC""")
                .param("user_id", userId).query(UserOrganization.class).list();
    }

    public List<AgentGrantOrganization> findAgentGrantOrganizations(int userId) {
        return jdbc.sql("""
                        SELECT o.id, o.name, ou.role, o.agent_write_enabled,
                               (SELECT COUNT(*) FROM projects p WHERE p.organization_id = o.id) AS project_count
                        FROM organizations o
                        INNER JOIN organization_users ou ON o.id = ou.organization_id
                        WHERE ou.user_id = :user_id
                        ORDER BY o.created_at ASC""")
                .param("user_id", userId).query(AgentGrantOrganization.class).list();
    }

    public void updateTimezone(int organizationId, String timezone) {
        jdbc.sql("UPDATE organizations SET timezone = :timezone WHERE id = :id")
                .param("timezone", timezone).param("id", organizationId).update();
    }

    public boolean getAgentWriteEnabled(int organizationId) {
        return jdbc.sql("SELECT agent_write_enabled FROM organizations WHERE id = :id")
                .param("id", organizationId).query(Boolean.class).optional().orElse(false);
    }

    public void setAgentWriteEnabled(int organizationId, boolean enabled) {
        jdbc.sql("UPDATE organizations SET agent_write_enabled = :enabled WHERE id = :id")
                .param("enabled", enabled).param("id", organizationId).update();
    }

    /** Of the organization that has the project, when the user is a member of it. */
    public Optional<AgentWritePolicy> agentWritePolicyForProject(UUID projectId, int userId) {
        return jdbc.sql("""
                        SELECT o.id AS organization_id, o.agent_write_enabled AS enabled
                        FROM projects p
                        JOIN organizations o ON o.id = p.organization_id
                        JOIN organization_users ou ON ou.organization_id = o.id AND ou.user_id = :user_id
                        WHERE p.id = :project_id""")
                .param("project_id", projectId).param("user_id", userId)
                .query(AgentWritePolicy.class).optional();
    }
}
