package com.tracewayapp.traceway.accounts;

import com.tracewayapp.traceway.accounts.Models.AgentGrantOrganization;
import com.tracewayapp.traceway.accounts.Models.Organization;
import com.tracewayapp.traceway.accounts.Models.OrganizationMember;
import com.tracewayapp.traceway.accounts.Models.UserOrganization;
import jakarta.inject.Inject;
import jakarta.inject.Singleton;
import org.jdbi.v3.core.Handle;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/** SQLite and PostgreSQL. */
@Singleton
public final class SqlOrganizationRepository implements OrganizationRepository {
    @Inject
    SqlOrganizationRepository() {
}

    @Override
    public Organization create(Handle tx, String name, String timezone) {
        Instant now = Instant.now();
        int id = tx.createUpdate("INSERT INTO organizations (name, timezone, created_at) VALUES (:name, :timezone, :created_at)")
                .bind("name", name).bind("timezone", timezone).bind("created_at", now)
                .executeAndReturnGeneratedKeys("id").mapTo(Integer.class).one();
        return new Organization(id, name, timezone, now);
    }

    @Override
    public boolean hasOrganizations(Handle tx) {
        return tx.createQuery("SELECT COUNT(*) as count FROM organizations").mapTo(Integer.class).one() > 0;
    }

    @Override
    public Optional<Organization> findFirst(Handle tx) {
        return tx.createQuery("SELECT id, name, timezone, created_at FROM organizations ORDER BY created_at ASC LIMIT 1")
                .mapTo(Organization.class).findFirst();
    }

    @Override
    public Optional<Organization> findByName(Handle tx, String name) {
        return tx.createQuery("SELECT id, name, timezone, created_at FROM organizations WHERE name = :name LIMIT 1")
                .bind("name", name).mapTo(Organization.class).findFirst();
    }

    @Override
    public Optional<Organization> findById(Handle tx, int id) {
        return tx.createQuery("SELECT id, name, timezone, created_at FROM organizations WHERE id = :id")
                .bind("id", id).mapTo(Organization.class).findFirst();
    }

    @Override
    public void addUser(Handle tx, int organizationId, int userId, String role) {
        tx.createUpdate("INSERT INTO organization_users (user_id, organization_id, role, created_at) VALUES (:user_id, :org_id, :role, :created_at)")
                .bind("user_id", userId).bind("org_id", organizationId).bind("role", role).bind("created_at", Instant.now())
                .execute();
    }

    @Override
    public String getUserRole(Handle tx, int organizationId, int userId) {
        return tx.createQuery("SELECT role FROM organization_users WHERE organization_id = :org_id AND user_id = :user_id")
                .bind("org_id", organizationId).bind("user_id", userId)
                .mapTo(String.class).findFirst().orElse("");
    }

    @Override
    public int countMembers(Handle tx, int organizationId) {
        return tx.createQuery("SELECT COUNT(*) as count FROM organization_users WHERE organization_id = :org_id")
                .bind("org_id", organizationId).mapTo(Integer.class).one();
    }

    @Override
    public List<OrganizationMember> getMembersWithDetails(Handle tx, int organizationId) {
        return tx.createQuery("""
                        SELECT u.id, u.email, u.name, ou.role, ou.created_at
                        FROM users u
                        JOIN organization_users ou ON u.id = ou.user_id
                        WHERE ou.organization_id = :org_id
                        ORDER BY ou.created_at ASC""")
                .bind("org_id", organizationId).mapTo(OrganizationMember.class).list();
    }

    @Override
    public void updateUserRole(Handle tx, int organizationId, int userId, String role) {
        tx.createUpdate("UPDATE organization_users SET role = :role WHERE organization_id = :org_id AND user_id = :user_id")
                .bind("role", role).bind("org_id", organizationId).bind("user_id", userId).execute();
    }

    @Override
    public void removeUser(Handle tx, int organizationId, int userId) {
        tx.createUpdate("DELETE FROM organization_users WHERE organization_id = :org_id AND user_id = :user_id")
                .bind("org_id", organizationId).bind("user_id", userId).execute();
    }

    @Override
    public boolean isUserMember(Handle tx, int organizationId, int userId) {
        return !getUserRole(tx, organizationId, userId).isEmpty();
    }

    @Override
    public boolean isUserMemberByEmail(Handle tx, int organizationId, String email) {
        return tx.createQuery("""
                        SELECT COUNT(*) as count
                        FROM organization_users ou
                        JOIN users u ON u.id = ou.user_id
                        WHERE ou.organization_id = :org_id AND u.email = :email""")
                .bind("org_id", organizationId).bind("email", email).mapTo(Integer.class).one() > 0;
    }

    @Override
    public List<UserOrganization> findByUserIdWithRoles(Handle tx, int userId) {
        return tx.createQuery("""
                        SELECT o.id, o.name, ou.role, o.timezone
                        FROM organizations o
                        INNER JOIN organization_users ou ON o.id = ou.organization_id
                        WHERE ou.user_id = :user_id
                        ORDER BY o.created_at ASC""")
                .bind("user_id", userId).mapTo(UserOrganization.class).list();
    }

    @Override
    public List<AgentGrantOrganization> findAgentGrantOrganizations(Handle tx, int userId) {
        return tx.createQuery("""
                        SELECT o.id, o.name, ou.role, o.agent_write_enabled,
                        	(SELECT COUNT(*) FROM projects p WHERE p.organization_id = o.id) AS project_count
                        FROM organizations o
                        INNER JOIN organization_users ou ON o.id = ou.organization_id
                        WHERE ou.user_id = :user_id
                        ORDER BY o.created_at ASC""")
                .bind("user_id", userId).mapTo(AgentGrantOrganization.class).list();
    }

    @Override
    public void updateTimezone(Handle tx, int organizationId, String timezone) {
        tx.createUpdate("UPDATE organizations SET timezone = :timezone WHERE id = :id")
                .bind("timezone", timezone).bind("id", organizationId).execute();
    }

    @Override
    public boolean getAgentWriteEnabled(Handle tx, int organizationId) {
        return tx.createQuery("SELECT agent_write_enabled FROM organizations WHERE id = :id")
                .bind("id", organizationId).mapTo(Boolean.class).findFirst().orElse(false);
    }

    @Override
    public void setAgentWriteEnabled(Handle tx, int organizationId, boolean enabled) {
        tx.createUpdate("UPDATE organizations SET agent_write_enabled = :enabled WHERE id = :id")
                .bind("enabled", enabled).bind("id", organizationId).execute();
    }

    record PolicyRow(int id, boolean agentWriteEnabled) {}

    @Override
    public Optional<AgentWritePolicy> agentWritePolicyForProject(Handle tx, UUID projectId, int userId) {
        return tx.createQuery("""
                        SELECT o.id, o.agent_write_enabled
                        FROM projects p
                        JOIN organizations o ON o.id = p.organization_id
                        JOIN organization_users ou ON ou.organization_id = o.id AND ou.user_id = :user_id
                        WHERE p.id = :project_id""")
                .bind("project_id", projectId).bind("user_id", userId)
                .mapTo(PolicyRow.class).findFirst()
                .map(r -> new AgentWritePolicy(r.id(), r.agentWriteEnabled()));
    }
}
