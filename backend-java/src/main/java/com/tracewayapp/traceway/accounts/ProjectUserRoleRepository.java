package com.tracewayapp.traceway.accounts;

import com.tracewayapp.traceway.accounts.Models.MemberProjectRole;
import com.tracewayapp.traceway.db.Repositories;
import org.jdbi.v3.core.Handle;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

/** {@code transactional.ProjectUserRoleRepository}: per-project role overrides (one implementation, SQL shared). */
public interface ProjectUserRoleRepository {
    static ProjectUserRoleRepository get() {
        return Repositories.get(ProjectUserRoleRepository.class);
    }

    List<MemberProjectRole> findByOrganizationAndUser(Handle tx, int organizationId, int userId);

    void upsert(Handle tx, UUID projectId, int userId, String role);

    void delete(Handle tx, UUID projectId, int userId);

    void deleteByOrganizationAndUser(Handle tx, int organizationId, int userId);

    /** SQLite and PostgreSQL. */
    final class Sql implements ProjectUserRoleRepository {
        @Override
        public List<MemberProjectRole> findByOrganizationAndUser(Handle tx, int organizationId, int userId) {
            return tx.createQuery("""
                            SELECT p.id as project_id, p.name, p.framework, pur.role
                            FROM projects p
                            LEFT JOIN project_user_roles pur ON pur.project_id = p.id AND pur.user_id = :user_id
                            WHERE p.organization_id = :org_id
                            ORDER BY p.created_at ASC""")
                    .bind("org_id", organizationId).bind("user_id", userId).mapTo(MemberProjectRole.class).list();
        }

        @Override
        public void upsert(Handle tx, UUID projectId, int userId, String role) {
            tx.createUpdate("""
                            INSERT INTO project_user_roles (project_id, user_id, role, created_at)
                            VALUES (:project_id, :user_id, :role, :created_at)
                            ON CONFLICT (project_id, user_id) DO UPDATE SET role = :role""")
                    .bind("project_id", projectId).bind("user_id", userId).bind("role", role)
                    .bind("created_at", Instant.now()).execute();
        }

        @Override
        public void delete(Handle tx, UUID projectId, int userId) {
            tx.createUpdate("DELETE FROM project_user_roles WHERE project_id = :project_id AND user_id = :user_id")
                    .bind("project_id", projectId).bind("user_id", userId).execute();
        }

        @Override
        public void deleteByOrganizationAndUser(Handle tx, int organizationId, int userId) {
            tx.createUpdate("""
                            DELETE FROM project_user_roles
                            WHERE user_id = :user_id
                            AND project_id IN (SELECT id FROM projects WHERE organization_id = :org_id)""")
                    .bind("user_id", userId).bind("org_id", organizationId).execute();
        }
    }
}
