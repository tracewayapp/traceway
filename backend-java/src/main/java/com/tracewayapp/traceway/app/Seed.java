package com.tracewayapp.traceway.app;

import com.tracewayapp.traceway.config.Log;
import com.tracewayapp.traceway.db.Db;
import com.tracewayapp.traceway.models.accounts.Organization;
import com.tracewayapp.traceway.models.projects.Project;
import com.tracewayapp.traceway.repositories.transactional.OrganizationRepository;
import com.tracewayapp.traceway.repositories.transactional.ProjectRepository;
import com.tracewayapp.traceway.repositories.transactional.UserRepository;
import com.tracewayapp.traceway.security.Passwords;
import com.tracewayapp.traceway.services.dashboards.TemplateInstaller;
import org.springframework.stereotype.Component;

/** {@code cmd/seed.go}: the first user and projects of a server inside another application. */
@Component
public class Seed {
    private final UserRepository userRepository;
    private final OrganizationRepository organizationRepository;
    private final ProjectRepository projectRepository;
    private final Db db;
    private final TemplateInstaller templateInstaller;

    Seed(UserRepository userRepository, OrganizationRepository organizationRepository, ProjectRepository projectRepository,
            Db db, TemplateInstaller templateInstaller) {
        this.userRepository = userRepository;
        this.organizationRepository = organizationRepository;
        this.projectRepository = projectRepository;
        this.db = db;
        this.templateInstaller = templateInstaller;
    }

    /** Does nothing without a user, or when the user exists: projects are only created with their organization. */
    public void run(SeedData data) {
        SeedData.User user = data.user();
        if (user == null) {
            return;
        }
        db.transaction(() -> {
            if (userRepository.findByEmail(user.email()).isPresent()) {
                Log.info("Seed: user %s already exists, skipping", user.email());
                return null;
            }
            var owner = userRepository.create(user.email(), "Admin", Passwords.hash(user.password()));
            Organization organization = organizationRepository.create("Default", "UTC");
            organizationRepository.addUser(organization.id(), owner.id(), "owner");
            for (SeedData.Project project : data.projects()) {
                Project created = Project.create(project.name(), project.framework(), organization.id(), project.token(),
                        project.sourceMapToken());
                projectRepository.create(created);
                templateInstaller.ensureClientDefault(created);
                Log.local("Seed: project \"%s\" token: %s, baseUrl: %s", project.name(), project.token(), data.serverUrl());
            }
            Log.info("Seed: created user %s, org \"%s\"", user.email(), organization.name());
            return null;
        });
    }
}
