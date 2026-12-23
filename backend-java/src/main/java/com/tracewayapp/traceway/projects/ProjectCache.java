package com.tracewayapp.traceway.projects;

import com.tracewayapp.traceway.db.Db;

import java.util.ArrayList;
import java.util.Comparator;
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
public final class ProjectCache {
    private ProjectCache() {}

    private static final ReentrantReadWriteLock LOCK = new ReentrantReadWriteLock();
    private static Map<String, Project> byToken = new HashMap<>();
    private static Map<UUID, Project> byId = new HashMap<>();
    private static Map<String, Project> bySourceMapToken = new HashMap<>();
    private static volatile long lastRefreshMillis;

    /** Loads every project from the main database. */
    public static void refresh() {
        List<Project> projects = Db.transaction(tx -> ProjectRepository.get().findAll(tx));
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
        LOCK.writeLock().lock();
        try {
            byToken = t;
            byId = i;
            bySourceMapToken = s;
            lastRefreshMillis = System.currentTimeMillis();
        } finally {
            LOCK.writeLock().unlock();
        }
    }

    public static Project getByToken(String token) {
        LOCK.readLock().lock();
        try {
            return byToken.get(token);
        } finally {
            LOCK.readLock().unlock();
        }
    }

    public static Project getById(UUID id) {
        LOCK.readLock().lock();
        try {
            return byId.get(id);
        } finally {
            LOCK.readLock().unlock();
        }
    }

    public static Project getBySourceMapToken(String token) {
        LOCK.readLock().lock();
        try {
            return bySourceMapToken.get(token);
        } finally {
            LOCK.readLock().unlock();
        }
    }

    /** Every project, oldest first. */
    public static List<Project> getAll() {
        LOCK.readLock().lock();
        try {
            List<Project> all = new ArrayList<>(byId.values());
            all.sort(Comparator.comparing(Project::createdAt));
            return all;
        } finally {
            LOCK.readLock().unlock();
        }
    }

    public static void addProject(Project p) {
        LOCK.writeLock().lock();
        try {
            byToken.put(p.token(), p);
            byId.put(p.id(), p);
            if (p.sourceMapToken() != null) {
                bySourceMapToken.put(p.sourceMapToken(), p);
            }
        } finally {
            LOCK.writeLock().unlock();
        }
    }

    /** Copies the editable settings onto the cached project (tokens and organization are kept). */
    public static void updateProject(Project p) {
        LOCK.writeLock().lock();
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
            LOCK.writeLock().unlock();
        }
    }

    private static void put(Project p) {
        byToken.put(p.token(), p);
        byId.put(p.id(), p);
        if (p.sourceMapToken() != null) {
            bySourceMapToken.put(p.sourceMapToken(), p);
        }
    }

    public static void removeProject(UUID id) {
        LOCK.writeLock().lock();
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
            LOCK.writeLock().unlock();
        }
    }

    public static void updateSourceMapToken(UUID projectId, String token) {
        LOCK.writeLock().lock();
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
            LOCK.writeLock().unlock();
        }
    }

    /** Re-reads one project after another replica changed it (PostgreSQL NOTIFY). */
    public static void reload(UUID projectId) {
        var p = Db.transaction(tx -> ProjectRepository.get().findById(tx, projectId));
        if (p.isEmpty()) {
            removeProject(projectId);
            return;
        }
        LOCK.writeLock().lock();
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
            LOCK.writeLock().unlock();
        }
    }

    public static long lastRefreshMillis() {
        return lastRefreshMillis;
    }

    public static int entries() {
        LOCK.readLock().lock();
        try {
            return byId.size();
        } finally {
            LOCK.readLock().unlock();
        }
    }
}
