package com.tracewayapp.traceway.services.projects;

import com.tracewayapp.traceway.models.projects.Project;
import com.tracewayapp.traceway.repositories.transactional.ProjectRepository;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Collectors;
import org.jspecify.annotations.Nullable;
import org.springframework.stereotype.Service;

/**
 * Every project in memory, since each upload of telemetry needs the one its token belongs to. Who changes a project says so
 * here right after the commit, before the client hears of the change and uses it.
 *
 * <p>The database is never read while the monitor is held: a caller may still hold the connection of its transaction.
 */
@Service
public class ProjectCache {
    private final ProjectRepository projectRepository;
    private final Map<UUID, Project> byId = new ConcurrentHashMap<>();
    private final Map<String, Project> byToken = new ConcurrentHashMap<>();
    private final Map<String, Project> bySourceMapToken = new ConcurrentHashMap<>();

    ProjectCache(ProjectRepository projectRepository) {
        this.projectRepository = projectRepository;
    }

    public @Nullable Project getById(UUID id) {
        return byId.get(id);
    }

    public @Nullable Project getByToken(String token) {
        return byToken.get(token);
    }

    public @Nullable Project getBySourceMapToken(String token) {
        return bySourceMapToken.get(token);
    }

    public int entries() {
        return byId.size();
    }

    /** Reads all projects again. */
    public void refresh() {
        List<Project> projects = projectRepository.findAll();
        Set<UUID> known = projects.stream().map(Project::id).collect(Collectors.toSet());
        synchronized (this) {
            projects.forEach(this::put);
            byId.keySet().stream().filter(id -> !known.contains(id)).toList().forEach(this::removeProject);
        }
    }

    /** Reads one project again, which another server changed. */
    public void reload(UUID id) {
        projectRepository.findById(id).ifPresentOrElse(this::addProject, () -> removeProject(id));
    }

    public synchronized void addProject(Project project) {
        put(project);
    }

    /** Takes over the settings. The tokens stay, which another request may have changed meanwhile. */
    public synchronized void updateProject(Project project) {
        Project cached = byId.get(project.id());
        if (cached != null) {
            put(new Project(cached.id(), project.name(), cached.token(), project.framework(), cached.organizationId(),
                    cached.createdAt(), cached.sourceMapToken(), project.dropHealthyHealthchecks(), project.healthcheckPaths(),
                    project.profileLabelAllowlist(), project.aiFlaggedTerms(), project.aiFlaggedLanguages()));
        }
    }

    public synchronized void updateSourceMapToken(UUID id, String token) {
        Project cached = byId.get(id);
        if (cached != null) {
            put(cached.withSourceMapToken(token));
        }
    }

    public synchronized void removeProject(UUID id) {
        Project cached = byId.remove(id);
        if (cached != null) {
            byToken.remove(cached.token());
            if (cached.sourceMapToken() != null) {
                bySourceMapToken.remove(cached.sourceMapToken());
            }
        }
    }

    private void put(Project project) {
        Project before = byId.put(project.id(), project);
        byToken.put(project.token(), project);
        if (project.sourceMapToken() != null) {
            bySourceMapToken.put(project.sourceMapToken(), project);
        }
        if (before != null) {
            forgetTokens(before, project);
        }
    }

    private void forgetTokens(Project before, Project now) {
        if (!before.token().equals(now.token())) {
            byToken.remove(before.token());
        }
        if (before.sourceMapToken() != null && !before.sourceMapToken().equals(now.sourceMapToken())) {
            bySourceMapToken.remove(before.sourceMapToken());
        }
    }
}
