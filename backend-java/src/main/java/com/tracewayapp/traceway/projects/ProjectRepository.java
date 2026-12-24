package com.tracewayapp.traceway.projects;

import com.tracewayapp.traceway.db.Repositories;
import org.jdbi.v3.core.Handle;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

/** {@code transactional.ProjectRepository}. Every method runs inside the caller's transaction. */
public interface ProjectRepository {
    static ProjectRepository get() {
        return Repositories.get(ProjectRepository.class);
    }

    /** Projects of every organization the user belongs to, with the effective role; tokens masked for readonly. */
    List<ProjectView> findAllViewsByUserId(Handle tx, int userId);

    /** {@code GetEffectiveRole}: owner/admin org role, else the project override, else the org role; "" if none. */
    String getEffectiveRole(Handle tx, UUID projectId, int userId);

    List<Project> findAll(Handle tx);

    Optional<Project> findById(Handle tx, UUID id);

    Optional<Project> findByToken(Handle tx, String token);

    Optional<Project> findBySourceMapToken(Handle tx, String token);

    List<Project> findByOrganizationId(Handle tx, int organizationId);

    List<Project> findByUserId(Handle tx, int userId);

    boolean userHasAccess(Handle tx, UUID projectId, int userId);

    /** Generates the ingest token (and an upload token for frameworks that upload build artifacts). */
    Project createWithOrganization(Handle tx, String name, String framework, int organizationId);

    /** Takes the tokens from the caller (a bootstrap file); an empty token is generated. */
    Project createWithOrganizationAndTokens(Handle tx, String name, String framework, int organizationId, String token,
                                            String sourceMapToken);

    /** Takes both tokens as they are; an empty upload token leaves the project without one. */
    Project createWithTokens(Handle tx, String name, String framework, int organizationId, String token, String sourceMapToken);

    String generateSourceMapToken(Handle tx, UUID projectId);

    /** {@code EnsureSourceMapToken}: a token for a project without one; never rotates an existing token. */
    EnsuredToken ensureSourceMapToken(Handle tx, UUID projectId);

    record EnsuredToken(String token, boolean added) {}

    Project update(Handle tx, UUID id, String name, String framework, Boolean dropHealthyHealthchecks,
                   List<String> healthcheckPaths, List<String> profileLabelAllowlist, List<String> aiFlaggedTerms,
                   List<String> aiFlaggedLanguages);

    void delete(Handle tx, UUID id);
}
