package com.tracewayapp.traceway.projects;

import com.tracewayapp.traceway.app.App;
import com.tracewayapp.traceway.app.Module;
import com.tracewayapp.traceway.auth.Access;
import com.tracewayapp.traceway.auth.AppAuth;
import com.tracewayapp.traceway.db.Db;
import com.tracewayapp.traceway.db.Dialect;
import com.tracewayapp.traceway.db.PgListener;
import com.tracewayapp.traceway.db.PgNotify;
import com.tracewayapp.traceway.http.Router;
import com.tracewayapp.traceway.middleware.Transactional;
import com.tracewayapp.traceway.util.Uuids;
import jakarta.inject.Inject;
import jakarta.inject.Singleton;
import java.util.UUID;

/**
 * The projects domain. Routes are registered exactly as {@code controllers/routes.go} registers them (same paths, same
 * middleware chains).
 */
@Singleton
public final class ProjectsModule implements Module {
    private final Db db;
    private final PgListener pgListener;
    private final ProjectCache projectCache;
    private final AppAuth appAuth;
    private final ProjectController projectController;
    private final Access access;
    private final Transactional transactional;
    private Thread listener;

    @Inject
    ProjectsModule(Db db, PgListener pgListener, ProjectCache projectCache, AppAuth appAuth, ProjectController projectController,
            Access access, Transactional transactional) {
        this.db = db;
        this.pgListener = pgListener;
        this.projectCache = projectCache;
        this.appAuth = appAuth;
        this.projectController = projectController;
        this.access = access;
        this.transactional = transactional;
    }

    @Override
    public String name() {
        return "projects";
    }

    /** Other replicas change projects too: on PostgreSQL, reload the ones they announce. */
    @Override
    public void start(App app) {
        if (db.mainDialect() == Dialect.POSTGRES) {
            listener = pgListener.start(PgNotify.PROJECT_CACHE_CHANNEL, id -> {
                UUID projectId = Uuids.parse(id);
                if (projectId != null) {
                    projectCache.reload(projectId);
                }
            }, projectCache::refresh);
        }
    }

    @Override
    public void stop(App app) {
        if (listener != null) {
            listener.interrupt();
        }
    }

    @Override
    public void routes(App app, Router.Group api, Router.Group root) {
        api.get("/projects", appAuth::authenticate, projectController::listProjects);
        api.post("/projects", appAuth::authenticate, access::requireProject, projectController::createProject);
        api.post("/projects/batch", appAuth::authenticate, transactional::handle, projectController::batchCreateProjects);
        api.put("/projects", appAuth::authenticate, access::requireProject, access::requireWrite, projectController::updateProject);
        api.delete("/projects", appAuth::authenticate, access::requireProject, access::requireWrite, projectController::deleteProject);
        api.post("/projects/source-map-token", appAuth::authenticate, access::requireProject, access::requireWrite, projectController::generateSourceMapToken);
    }
}
