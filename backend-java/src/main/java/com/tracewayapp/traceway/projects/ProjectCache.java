package com.tracewayapp.traceway.projects;

import com.tracewayapp.traceway.db.Db;
import jakarta.inject.Inject;
import jakarta.inject.Singleton;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.locks.ReentrantReadWriteLock;

/**
 * {@code cache.ProjectCache}: every project in memory, by ingest token, id and upload token. Ingest authenticates
 * against it, so it must hold a project before the response that created it leaves (callers update it in an
 * {@code onCommit} hook or right after their own transaction).
 */
@Singleton
public final class ProjectCache {
    private final Db db;
    private final ProjectRepository projectRepository;
    private final ReentrantReadWriteLock lock = new ReentrantReadWriteLock();
    private Map<String, Project> byToken = new HashMap<>();
    private Map<UUID, Project> byId = new HashMap<>();
    private Map<String, Project> bySourceMapToken = new HashMap<>();
    private volatile long lastRefreshMillis;

    @Inject
    ProjectCache(Db db, ProjectRepository projectRepository) {
        this.db = db;
        this.projectRepository = projectRepository;
    }

    /** Loads every project from the main database. */
    public void refresh() {
        List<Project> projects = db.transaction(tx -> projectRepository.findAll(tx));
        Map<String, Project> t = new HashMap<>();
        Map<UUID, Project> i = new HashMap<>();
        Map<String, Project> s = new HashMap<>();
        for (Project p : projects) {
            t.put(p.token(), p);
            i.put(p.id(), p);
            if (p.sourceMapToken() != null) {
                s.put(p.sourceMapToken(), p);
            }
        }
        lock.writeLock().lock();
        try {
            byToken = t;
            byId = i;
            bySourceMapToken = s;
            lastRefreshMillis = System.currentTimeMillis();
        } finally {
            lock.writeLock().unlock();
        }
    }

    public Project getByToken(String token) {
        lock.readLock().lock();
        try {
            return byToken.get(token);
        } finally {
            lock.readLock().unlock();
        }
    }

    public Project getById(UUID id) {
        lock.readLock().lock();
        try {
            return byId.get(id);
        } finally {
            lock.readLock().unlock();
        }
    }

    public Project getBySourceMapToken(String token) {
        lock.readLock().lock();
        try {
            return bySourceMapToken.get(token);
        } finally {
            lock.readLock().unlock();
        }
    }

    public void addProject(Project p) {
        lock.writeLock().lock();
        try {
            byToken.put(p.token(), p);
            byId.put(p.id(), p);
            if (p.sourceMapToken() != null) {
                bySourceMapToken.put(p.sourceMapToken(), p);
            }
        } finally {
            lock.writeLock().unlock();
        }
    }

    /** Copies the editable settings onto the cached project (tokens and organization are kept). */
    public void updateProject(Project p) {
        lock.writeLock().lock();
        try {
            Project cached = byId.get(p.id());
            if (cached == null) {
                return;
            }
            Project merged = new Project(cached.id(), p.name(), cached.token(), p.framework(), cached.organizationId(),
                    cached.createdAt(), cached.sourceMapToken(), p.dropHealthyHealthchecks(), p.healthcheckPaths(),
                    p.profileLabelAllowlist(), p.aiFlaggedTerms(), p.aiFlaggedLanguages());
            put(merged);
        } finally {
            lock.writeLock().unlock();
        }
    }

    private void put(Project p) {
        byToken.put(p.token(), p);
        byId.put(p.id(), p);
        if (p.sourceMapToken() != null) {
            bySourceMapToken.put(p.sourceMapToken(), p);
        }
    }

    public void removeProject(UUID id) {
        lock.writeLock().lock();
        try {
            Project p = byId.remove(id);
            if (p == null) {
                return;
            }
            byToken.remove(p.token());
            if (p.sourceMapToken() != null) {
                bySourceMapToken.remove(p.sourceMapToken());
            }
        } finally {
            lock.writeLock().unlock();
        }
    }

    public void updateSourceMapToken(UUID projectId, String token) {
        lock.writeLock().lock();
        try {
            Project p = byId.get(projectId);
            if (p == null) {
                return;
            }
            if (p.sourceMapToken() != null) {
                bySourceMapToken.remove(p.sourceMapToken());
            }
            put(p.withSourceMapToken(token));
        } finally {
            lock.writeLock().unlock();
        }
    }

    /** Re-reads one project after another replica changed it (PostgreSQL NOTIFY). */
    public void reload(UUID projectId) {
        var p = db.transaction(tx -> projectRepository.findById(tx, projectId));
        if (p.isEmpty()) {
            removeProject(projectId);
            return;
        }
        lock.writeLock().lock();
        try {
            Project old = byId.get(projectId);
            if (old != null) {
                byToken.remove(old.token());
                if (old.sourceMapToken() != null) {
                    bySourceMapToken.remove(old.sourceMapToken());
                }
            }
            put(p.get());
        } finally {
            lock.writeLock().unlock();
        }
    }

    public long lastRefreshMillis() {
        return lastRefreshMillis;
    }

    public int entries() {
        lock.readLock().lock();
        try {
            return byId.size();
        } finally {
            lock.readLock().unlock();
        }
    }
}
