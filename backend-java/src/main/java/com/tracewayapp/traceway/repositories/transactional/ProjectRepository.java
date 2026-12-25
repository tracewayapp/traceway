package com.tracewayapp.traceway.repositories.transactional;

import com.tracewayapp.traceway.db.Database;
import com.tracewayapp.traceway.db.PgNotify;
import com.tracewayapp.traceway.models.projects.Project;
import com.tracewayapp.traceway.models.projects.UserProject;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.jspecify.annotations.Nullable;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/** SQLite and PostgreSQL. Every change is announced to the other instances, which keep the projects in memory. */
@Repository
public class ProjectRepository {
    private static final String SELECT = "SELECT " + Project.COLUMNS + " FROM projects";

    /** Tables whose rows go with their project. */
    private static final List<String> RELATED = List.of("notification_rules", "notification_channels", "widget_groups",
            "project_dashboards", "starred_dashboard_widgets", "source_maps", "metric_registry", "project_user_roles",
            "sdk_config_rules", "sdk_captures");

    private final JdbcClient jdbc;
    private final PgNotify pgNotify;

    ProjectRepository(JdbcClient jdbc, PgNotify pgNotify) {
        this.jdbc = jdbc;
        this.pgNotify = pgNotify;
    }

    public List<Project> findAll() {
        return jdbc.sql(SELECT + " ORDER BY created_at ASC").query(Project.class).list();
    }

    public Optional<Project> findById(UUID id) {
        return jdbc.sql(SELECT + " WHERE id = :id").param("id", id).query(Project.class).optional();
    }

    public List<Project> findByOrganizationId(int organizationId) {
        return jdbc.sql(SELECT + " WHERE organization_id = :org_id ORDER BY created_at ASC")
                .param("org_id", organizationId).query(Project.class).list();
    }

    /** The projects of every organization the user belongs to, oldest first. */
    public List<Project> findByUserId(int userId) {
        return jdbc.sql("""
                        SELECT p.id, p.name, p.token, p.framework, p.organization_id, p.created_at, p.source_map_token,
                               p.drop_healthy_healthchecks, p.healthcheck_paths, p.profile_label_allowlist, p.ai_flagged_terms,
                               p.ai_flagged_languages
                        FROM projects p
                        INNER JOIN organization_users ou ON p.organization_id = ou.organization_id
                        WHERE ou.user_id = :user_id
                        ORDER BY p.created_at ASC""")
                .param("user_id", userId).query(Project.class).list();
    }

    /** The same, each with what the user may do in it. */
    public List<UserProject> findByUserIdWithRoles(int userId) {
        return jdbc.sql("""
                        SELECT p.id, p.name, p.token, p.framework, p.organization_id, p.created_at, p.source_map_token,
                               p.drop_healthy_healthchecks, p.healthcheck_paths, p.profile_label_allowlist, p.ai_flagged_terms,
                               p.ai_flagged_languages, ou.role AS organization_role, pur.role AS override_role
                        FROM projects p
                        INNER JOIN organization_users ou ON p.organization_id = ou.organization_id
                        LEFT JOIN project_user_roles pur ON pur.project_id = p.id AND pur.user_id = :user_id
                        WHERE ou.user_id = :user_id
                        ORDER BY p.created_at ASC""")
                .param("user_id", userId).query(UserProjectRow.class).list().stream().map(UserProjectRow::toUserProject).toList();
    }

    private record UserProjectRow(UUID id, String name, String token, String framework, Integer organizationId, Instant createdAt,
            String sourceMapToken, boolean dropHealthyHealthchecks, List<String> healthcheckPaths,
            List<String> profileLabelAllowlist, List<String> aiFlaggedTerms, List<String> aiFlaggedLanguages,
            String organizationRole, String overrideRole) {

        UserProject toUserProject() {
            Project project = new Project(id, name, token, framework, organizationId, createdAt, sourceMapToken,
                    dropHealthyHealthchecks, healthcheckPaths, profileLabelAllowlist, aiFlaggedTerms, aiFlaggedLanguages);
            return new UserProject(project, effectiveRole(organizationRole, overrideRole));
        }
    }

    /** What the user may do in the project; {@code ""} when it is of an organization they do not belong to. */
    public String getEffectiveRole(UUID projectId, int userId) {
        return jdbc.sql("""
                        SELECT ou.role AS organization_role, pur.role AS override_role
                        FROM projects p
                        INNER JOIN organization_users ou ON ou.organization_id = p.organization_id AND ou.user_id = :user_id
                        LEFT JOIN project_user_roles pur ON pur.project_id = p.id AND pur.user_id = :user_id
                        WHERE p.id = :project_id""")
                .param("user_id", userId).param("project_id", projectId)
                .query((row, _) -> effectiveRole(row.getString(1), row.getString(2))).optional().orElse("");
    }

    /** Owners and administrators have full access to every project; what anyone else may do can be set for each. */
    private static String effectiveRole(String organizationRole, @Nullable String overrideRole) {
        boolean overridable = !organizationRole.equals("owner") && !organizationRole.equals("admin");
        return overridable && overrideRole != null ? overrideRole : organizationRole;
    }

    public boolean userHasAccess(UUID projectId, int userId) {
        return jdbc.sql("""
                        SELECT COUNT(*)
                        FROM projects p
                        INNER JOIN organization_users ou ON p.organization_id = ou.organization_id
                        WHERE p.id = :project_id AND ou.user_id = :user_id""")
                .param("project_id", projectId).param("user_id", userId)
                .query(Integer.class).single() > 0;
    }

    public void create(Project project) {
        settings(jdbc.sql("""
                        INSERT INTO projects (id, name, token, framework, organization_id, created_at, source_map_token,
                            drop_healthy_healthchecks, healthcheck_paths, profile_label_allowlist, ai_flagged_terms,
                            ai_flagged_languages)
                        VALUES (:id, :name, :token, :framework, :organization_id, :created_at, :source_map_token,
                            :drop_healthchecks, :healthcheck_paths, :profile_labels, :flagged_terms,
                            :flagged_languages)"""), project)
                .param("token", project.token()).param("organization_id", project.organizationId())
                .param("created_at", project.createdAt()).param("source_map_token", project.sourceMapToken()).update();
        pgNotify.projectCacheChanged(project.id());
    }

    /** Saves what people can change about a project, which its tokens and its organization are not. */
    public void updateSettings(Project project) {
        settings(jdbc.sql("""
                        UPDATE projects
                        SET name = :name, framework = :framework, drop_healthy_healthchecks = :drop_healthchecks,
                            healthcheck_paths = :healthcheck_paths, profile_label_allowlist = :profile_labels,
                            ai_flagged_terms = :flagged_terms, ai_flagged_languages = :flagged_languages
                        WHERE id = :id"""), project)
                .update();
        pgNotify.projectCacheChanged(project.id());
    }

    private static JdbcClient.StatementSpec settings(JdbcClient.StatementSpec statement, Project project) {
        return statement.param("id", project.id()).param("name", project.name()).param("framework", project.framework())
                .param("drop_healthchecks", project.dropHealthyHealthchecks())
                .param("healthcheck_paths", Database.stringListValue(project.healthcheckPaths()))
                .param("profile_labels", Database.stringListValue(project.profileLabelAllowlist()))
                .param("flagged_terms", Database.stringListValue(project.aiFlaggedTerms()))
                .param("flagged_languages", Database.stringListValue(project.aiFlaggedLanguages()));
    }

    public void setSourceMapToken(UUID id, String token) {
        jdbc.sql("UPDATE projects SET source_map_token = :token WHERE id = :id").param("token", token).param("id", id).update();
        pgNotify.projectCacheChanged(id);
    }

    /** False, and nothing changes, when the project has such a token already. */
    public boolean setMissingSourceMapToken(UUID id, String token) {
        boolean set = jdbc.sql("UPDATE projects SET source_map_token = :token WHERE id = :id AND source_map_token IS NULL")
                .param("token", token).param("id", id).update() > 0;
        if (set) {
            pgNotify.projectCacheChanged(id);
        }
        return set;
    }

    public void delete(UUID id) {
        for (String table : RELATED) {
            jdbc.sql("DELETE FROM " + table + " WHERE project_id = :project_id").param("project_id", id).update();
        }
        jdbc.sql("DELETE FROM projects WHERE id = :id").param("id", id).update();
        pgNotify.projectCacheChanged(id);
    }
}
