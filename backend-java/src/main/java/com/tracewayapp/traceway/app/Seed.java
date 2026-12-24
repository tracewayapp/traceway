package com.tracewayapp.traceway.app;

import com.tracewayapp.traceway.accounts.Models.Organization;
import com.tracewayapp.traceway.accounts.OrganizationRepository;
import com.tracewayapp.traceway.accounts.UserRepository;
import com.tracewayapp.traceway.auth.Passwords;
import com.tracewayapp.traceway.config.Log;
import com.tracewayapp.traceway.dashboards.TemplateInstaller;
import com.tracewayapp.traceway.db.Db;
import com.tracewayapp.traceway.projects.ProjectRepository;
import jakarta.inject.Inject;
import jakarta.inject.Singleton;

import java.util.List;

/** {@code cmd/seed.go}: the first user and projects of a server inside another application. */
@Singleton
public final class Seed {
    private final UserRepository userRepository;
    private final OrganizationRepository organizationRepository;
    private final ProjectRepository projectRepository;
    private final Db db;
    private final TemplateInstaller templateInstaller;

    @Inject
    Seed(UserRepository userRepository, OrganizationRepository organizationRepository, ProjectRepository projectRepository,
            Db db, TemplateInstaller templateInstaller) {
        this.userRepository = userRepository;
        this.organizationRepository = organizationRepository;
        this.projectRepository = projectRepository;
        this.db = db;
        this.templateInstaller = templateInstaller;
    }

    public record User(String email, String password) {}

    /** @param sourceMapToken empty for a project that uploads no build artifacts */
    public record Project(String name, String framework, String token, String sourceMapToken) {}

    /** Does nothing without a user, or when the user exists: projects are only created with their organization. */
    public void run(User user, List<Project> projects, String serverUrl) {
        if (user == null) {
            return;
        }
        db.transaction(tx -> {
            if (userRepository.findByEmail(tx, user.email()).isPresent()) {
                Log.logf("Seed: user %s already exists, skipping", user.email());
                return null;
            }
            var owner = userRepository.create(tx, user.email(), "Admin", Passwords.hash(user.password()));
            Organization organization = organizationRepository.create(tx, "Default", "UTC");
            organizationRepository.addUser(tx, organization.id(), owner.id(), "owner");
            for (Project project : projects) {
                templateInstaller.ensureClientDefault(tx, projectRepository.createWithTokens(tx, project.name(),
                        project.framework(), organization.id(), project.token(), project.sourceMapToken()));
                Log.local("Seed: project \"%s\" token: %s, baseUrl: %s", project.name(), project.token(), serverUrl);
            }
            Log.logf("Seed: created user %s, org \"%s\"", user.email(), organization.name());
            return null;
        });
    }
}
