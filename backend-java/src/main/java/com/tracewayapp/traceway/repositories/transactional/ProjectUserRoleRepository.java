package com.tracewayapp.traceway.repositories.transactional;

import com.tracewayapp.traceway.models.accounts.MemberProjectRole;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/** What a member may do in one project when that is not what they may do in the organization. SQLite and PostgreSQL. */
@Repository
public class ProjectUserRoleRepository {
    private final JdbcClient jdbc;

    ProjectUserRoleRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    /** Every project of the organization, with the role set for this user or null. */
    public List<MemberProjectRole> findByOrganizationAndUser(int organizationId, int userId) {
        return jdbc.sql("""
                        SELECT p.id AS project_id, p.name, p.framework, pur.role
                        FROM projects p
                        LEFT JOIN project_user_roles pur ON pur.project_id = p.id AND pur.user_id = :user_id
                        WHERE p.organization_id = :org_id
                        ORDER BY p.created_at ASC""")
                .param("org_id", organizationId).param("user_id", userId).query(MemberProjectRole.class).list();
    }

    public void upsert(UUID projectId, int userId, String role) {
        jdbc.sql("""
                        INSERT INTO project_user_roles (project_id, user_id, role, created_at)
                        VALUES (:project_id, :user_id, :role, :created_at)
                        ON CONFLICT (project_id, user_id) DO UPDATE SET role = :role""")
                .param("project_id", projectId).param("user_id", userId).param("role", role)
                .param("created_at", Instant.now()).update();
    }

    public void delete(UUID projectId, int userId) {
        jdbc.sql("DELETE FROM project_user_roles WHERE project_id = :project_id AND user_id = :user_id")
                .param("project_id", projectId).param("user_id", userId).update();
    }

    public void deleteByOrganizationAndUser(int organizationId, int userId) {
        jdbc.sql("""
                        DELETE FROM project_user_roles
                        WHERE user_id = :user_id
                        AND project_id IN (SELECT id FROM projects WHERE organization_id = :org_id)""")
                .param("user_id", userId).param("org_id", organizationId).update();
    }
}
