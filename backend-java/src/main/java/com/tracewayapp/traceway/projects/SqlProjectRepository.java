package com.tracewayapp.traceway.projects;

import com.tracewayapp.traceway.db.Database;
import com.tracewayapp.traceway.db.PgNotify;
import com.tracewayapp.traceway.util.Uuids;
import jakarta.inject.Inject;
import jakarta.inject.Singleton;
import org.jdbi.v3.core.Handle;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/** The SQLite and PostgreSQL project repository (the Go twins are byte-identical). */
@Singleton
public final class SqlProjectRepository implements ProjectRepository {
    static final String HIDDEN_TOKEN = "read-only-hidden-token";
    static final List<String> DEFAULT_LANGUAGES = List.of("en");

    private final ProjectHooks projectHooks;
    private final PgNotify pgNotify;

    @Inject
    SqlProjectRepository(ProjectHooks projectHooks, PgNotify pgNotify) {
        this.projectHooks = projectHooks;
        this.pgNotify = pgNotify;
    }

    record ProjectWithRole(UUID id, String name, String token, String framework, Integer organizationId,
                           Instant createdAt, String sourceMapToken, boolean dropHealthyHealthchecks,
                           List<String> healthcheckPaths, List<String> profileLabelAllowlist, List<String> aiFlaggedTerms,
                           List<String> aiFlaggedLanguages, String role, String overrideRole) {}

    record EffectiveRoleRow(String orgRole, String overrideRole) {}

    static String effectiveRole(String orgRole, String overrideRole) {
        if (orgRole.equals("owner") || orgRole.equals("admin")) {
            return orgRole;
        }
        return overrideRole != null ? overrideRole : orgRole;
    }

    @Override
    public List<ProjectView> findAllViewsByUserId(Handle tx, int userId) {
        List<ProjectWithRole> rows = tx.createQuery("""
                        SELECT DISTINCT p.id, p.name, p.token, p.framework, p.organization_id, p.created_at, p.source_map_token, p.drop_healthy_healthchecks, p.healthcheck_paths, p.profile_label_allowlist, p.ai_flagged_terms, p.ai_flagged_languages, ou.role, pur.role as override_role
                        FROM projects p
                        INNER JOIN organization_users ou ON p.organization_id = ou.organization_id
                        LEFT JOIN project_user_roles pur ON pur.project_id = p.id AND pur.user_id = :user_id
                        WHERE ou.user_id = :user_id
                        ORDER BY p.created_at ASC""")
                .bind("user_id", userId)
                .mapTo(ProjectWithRole.class)
                .list();
        List<ProjectView> out = new ArrayList<>(rows.size());
        for (ProjectWithRole r : rows) {
            String role = effectiveRole(r.role(), r.overrideRole());
            String token = r.token();
            String sourceMapToken = r.sourceMapToken();
            if (role.equals("readonly")) {
                token = HIDDEN_TOKEN;
                sourceMapToken = null;
            }
            Project p = new Project(r.id(), r.name(), token, r.framework(), r.organizationId(), r.createdAt(),
                    sourceMapToken, r.dropHealthyHealthchecks(), r.healthcheckPaths(), r.profileLabelAllowlist(),
                    r.aiFlaggedTerms(), r.aiFlaggedLanguages());
            out.add(ProjectView.of(p, "", role));
        }
        return out;
    }

    @Override
    public String getEffectiveRole(Handle tx, UUID projectId, int userId) {
        return tx.createQuery("""
                        SELECT ou.role as org_role, pur.role as override_role
                        FROM projects p
                        INNER JOIN organization_users ou ON ou.organization_id = p.organization_id AND ou.user_id = :user_id
                        LEFT JOIN project_user_roles pur ON pur.project_id = p.id AND pur.user_id = :user_id
                        WHERE p.id = :project_id""")
                .bind("user_id", userId)
                .bind("project_id", projectId)
                .mapTo(EffectiveRoleRow.class)
                .findFirst()
                .map(r -> effectiveRole(r.orgRole(), r.overrideRole()))
                .orElse("");
    }

    @Override
    public List<Project> findAll(Handle tx) {
        return tx.createQuery("SELECT " + Project.COLUMNS + " FROM projects ORDER BY created_at ASC")
                .mapTo(Project.class).list();
    }

    @Override
    public Optional<Project> findById(Handle tx, UUID id) {
        return tx.createQuery("SELECT " + Project.COLUMNS + " FROM projects WHERE id = :id")
                .bind("id", id).mapTo(Project.class).findFirst();
    }

    @Override
    public Optional<Project> findByToken(Handle tx, String token) {
        return tx.createQuery("SELECT " + Project.COLUMNS + " FROM projects WHERE token = :token")
                .bind("token", token).mapTo(Project.class).findFirst();
    }

    @Override
    public Optional<Project> findBySourceMapToken(Handle tx, String token) {
        return tx.createQuery("SELECT " + Project.COLUMNS + " FROM projects WHERE source_map_token = :smt")
                .bind("smt", token).mapTo(Project.class).findFirst();
    }

    @Override
    public List<Project> findByOrganizationId(Handle tx, int organizationId) {
        return tx.createQuery("SELECT " + Project.COLUMNS + " FROM projects WHERE organization_id = :org_id ORDER BY created_at ASC")
                .bind("org_id", organizationId).mapTo(Project.class).list();
    }

    @Override
    public List<Project> findByUserId(Handle tx, int userId) {
        return tx.createQuery("""
                        SELECT DISTINCT p.id, p.name, p.token, p.framework, p.organization_id, p.created_at, p.source_map_token, p.drop_healthy_healthchecks, p.healthcheck_paths, p.profile_label_allowlist, p.ai_flagged_terms, p.ai_flagged_languages
                        FROM projects p
                        INNER JOIN organization_users ou ON p.organization_id = ou.organization_id
                        WHERE ou.user_id = :user_id
                        ORDER BY p.created_at ASC""")
                .bind("user_id", userId).mapTo(Project.class).list();
    }

    @Override
    public boolean userHasAccess(Handle tx, UUID projectId, int userId) {
        return tx.createQuery("""
                        SELECT COUNT(*) as count
                        FROM projects p
                        INNER JOIN organization_users ou ON p.organization_id = ou.organization_id
                        WHERE p.id = :project_id AND ou.user_id = :user_id""")
                .bind("project_id", projectId).bind("user_id", userId)
                .mapTo(Integer.class).one() > 0;
    }

    @Override
    public Project createWithOrganization(Handle tx, String name, String framework, int organizationId) {
        return createWithOrganizationAndTokens(tx, name, framework, organizationId, "", "");
    }

    @Override
    public Project createWithOrganizationAndTokens(Handle tx, String name, String framework, int organizationId,
                                                   String token, String sourceMapToken) {
        if (token == null || token.isEmpty()) {
            token = Uuids.secureToken();
        }
        if ((sourceMapToken == null || sourceMapToken.isEmpty()) && Project.uploadsBuildArtifacts(framework)) {
            sourceMapToken = Uuids.secureToken();
        }
        return createWithTokens(tx, name, framework, organizationId, token, sourceMapToken);
    }

    @Override
    public Project createWithTokens(Handle tx, String name, String framework, int organizationId, String token,
                                    String sourceMapToken) {
        Project p = new Project(Uuids.random(), name, token, framework, organizationId, Instant.now(),
                sourceMapToken == null || sourceMapToken.isEmpty() ? null : sourceMapToken, true, null, List.of(),
                List.of(), DEFAULT_LANGUAGES);
        insert(tx, p);
        pgNotify.projectCacheChanged(tx, p.id());
        projectHooks.runAfterInsert(tx, p);
        return p;
    }

    private static void insert(Handle tx, Project p) {
        tx.createUpdate("""
                        INSERT INTO projects (id, name, token, framework, organization_id, created_at, source_map_token, drop_healthy_healthchecks, healthcheck_paths, profile_label_allowlist, ai_flagged_terms, ai_flagged_languages)
                        VALUES (:id, :name, :token, :framework, :organization_id, :created_at, :source_map_token, :drop, :hc, :pla, :aft, :afl)""")
                .bind("id", p.id())
                .bind("name", p.name())
                .bind("token", p.token())
                .bind("framework", p.framework())
                .bind("organization_id", p.organizationId())
                .bind("created_at", p.createdAt())
                .bind("source_map_token", p.sourceMapToken())
                .bind("drop", p.dropHealthyHealthchecks())
                .bind("hc", Database.stringListValue(p.healthcheckPaths()))
                .bind("pla", Database.stringListValue(p.profileLabelAllowlist()))
                .bind("aft", Database.stringListValue(p.aiFlaggedTerms()))
                .bind("afl", Database.stringListValue(p.aiFlaggedLanguages()))
                .execute();
    }

    /** {@code lit.UpdateNamed[models.Project]}: every column. */
    private static void updateAll(Handle tx, Project p) {
        tx.createUpdate("""
                        UPDATE projects SET name = :name, token = :token, framework = :framework, organization_id = :organization_id, created_at = :created_at, source_map_token = :source_map_token, drop_healthy_healthchecks = :drop, healthcheck_paths = :hc, profile_label_allowlist = :pla, ai_flagged_terms = :aft, ai_flagged_languages = :afl
                        WHERE id = :id""")
                .bind("id", p.id())
                .bind("name", p.name())
                .bind("token", p.token())
                .bind("framework", p.framework())
                .bind("organization_id", p.organizationId())
                .bind("created_at", p.createdAt())
                .bind("source_map_token", p.sourceMapToken())
                .bind("drop", p.dropHealthyHealthchecks())
                .bind("hc", Database.stringListValue(p.healthcheckPaths()))
                .bind("pla", Database.stringListValue(p.profileLabelAllowlist()))
                .bind("aft", Database.stringListValue(p.aiFlaggedTerms()))
                .bind("afl", Database.stringListValue(p.aiFlaggedLanguages()))
                .execute();
    }

    @Override
    public String generateSourceMapToken(Handle tx, UUID projectId) {
        Project p = findById(tx, projectId).orElseThrow(() -> new IllegalStateException("project not found: " + projectId));
        String token = Uuids.secureToken();
        updateAll(tx, p.withSourceMapToken(token));
        pgNotify.projectCacheChanged(tx, projectId);
        return token;
    }

    @Override
    public EnsuredToken ensureSourceMapToken(Handle tx, UUID projectId) {
        String candidate = Uuids.secureToken();
        int changed = tx.createUpdate("UPDATE projects SET source_map_token = :token WHERE id = :id AND source_map_token IS NULL")
                .bind("token", candidate).bind("id", projectId).execute();
        if (changed == 0) {
            String existing = tx.createQuery("SELECT source_map_token FROM projects WHERE id = :id")
                    .bind("id", projectId).mapTo(String.class).one();
            return new EnsuredToken(existing, false);
        }
        pgNotify.projectCacheChanged(tx, projectId);
        return new EnsuredToken(candidate, true);
    }

    @Override
    public Project update(Handle tx, UUID id, String name, String framework, Boolean dropHealthyHealthchecks,
                          List<String> healthcheckPaths, List<String> profileLabelAllowlist, List<String> aiFlaggedTerms,
                          List<String> aiFlaggedLanguages) {
        Project p = findById(tx, id).orElseThrow(() -> new IllegalStateException("project not found: " + id));
        Project updated = new Project(p.id(), name, p.token(), framework, p.organizationId(), p.createdAt(),
                p.sourceMapToken(),
                dropHealthyHealthchecks != null ? dropHealthyHealthchecks : p.dropHealthyHealthchecks(),
                healthcheckPaths != null ? healthcheckPaths : p.healthcheckPaths(),
                profileLabelAllowlist != null ? profileLabelAllowlist : p.profileLabelAllowlist(),
                aiFlaggedTerms != null ? aiFlaggedTerms : p.aiFlaggedTerms(),
                aiFlaggedLanguages != null ? aiFlaggedLanguages : p.aiFlaggedLanguages());
        updateAll(tx, updated);
        pgNotify.projectCacheChanged(tx, id);
        return updated;
    }

    private static final List<String> RELATED = List.of("notification_rules", "notification_channels", "widget_groups",
            "project_dashboards", "starred_dashboard_widgets", "source_maps", "metric_registry", "project_user_roles",
            "sdk_config_rules", "sdk_captures");

    @Override
    public void delete(Handle tx, UUID id) {
        for (String table : RELATED) {
            tx.createUpdate("DELETE FROM " + table + " WHERE project_id = :project_id").bind("project_id", id).execute();
        }
        tx.createUpdate("DELETE FROM projects WHERE id = :id").bind("id", id).execute();
        pgNotify.projectCacheChanged(tx, id);
    }
}
