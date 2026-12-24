package com.tracewayapp.traceway.app;

import com.tracewayapp.traceway.accounts.Models.Organization;
import com.tracewayapp.traceway.accounts.OrganizationRepository;
import com.tracewayapp.traceway.accounts.UserRepository;
import com.tracewayapp.traceway.auth.Passwords;
import com.tracewayapp.traceway.config.Log;
import com.tracewayapp.traceway.dashboards.TemplateInstaller;
import com.tracewayapp.traceway.db.Db;
import com.tracewayapp.traceway.projects.ProjectRepository;

import java.util.List;

/** {@code cmd/seed.go}: the first user and projects of a server inside another application. */
public final class Seed {
    private Seed() {}

    public record User(String email, String password) {}

    /** @param sourceMapToken empty for a project that uploads no build artifacts */
    public record Project(String name, String framework, String token, String sourceMapToken) {}

    /** Does nothing without a user, or when the user exists: projects are only created with their organization. */
    public static void run(User user, List<Project> projects, String serverUrl) {
        if (user == null) {
            return;
        }
        Db.transaction(tx -> {
            if (UserRepository.get().findByEmail(tx, user.email()).isPresent()) {
                Log.logf("Seed: user %s already exists, skipping", user.email());
                return null;
            }
            var owner = UserRepository.get().create(tx, user.email(), "Admin", Passwords.hash(user.password()));
            Organization organization = OrganizationRepository.get().create(tx, "Default", "UTC");
            OrganizationRepository.get().addUser(tx, organization.id(), owner.id(), "owner");
            for (Project project : projects) {
                TemplateInstaller.ensureClientDefault(tx, ProjectRepository.get().createWithTokens(tx, project.name(),
                        project.framework(), organization.id(), project.token(), project.sourceMapToken()));
                Log.local("Seed: project \"%s\" token: %s, baseUrl: %s", project.name(), project.token(), serverUrl);
            }
            Log.logf("Seed: created user %s, org \"%s\"", user.email(), organization.name());
            return null;
        });
    }
}
