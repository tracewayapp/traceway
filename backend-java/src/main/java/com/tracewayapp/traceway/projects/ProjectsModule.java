package com.tracewayapp.traceway.projects;

import com.tracewayapp.traceway.app.App;
import com.tracewayapp.traceway.app.Module;
import com.tracewayapp.traceway.auth.Access;
import com.tracewayapp.traceway.db.Repositories;
import com.tracewayapp.traceway.auth.AppAuth;
import com.tracewayapp.traceway.http.Router;
import com.tracewayapp.traceway.middleware.Transactional;

/**
 * The projects domain. Routes are registered exactly as {@code controllers/routes.go} registers them (same paths, same
 * middleware chains); {@code Stub.todo} marks a handler not ported yet.
 */
public final class ProjectsModule implements Module {
    @Override
    public String name() {
        return "projects";
    }

    @Override
    public void init(App app) {
        Repositories.register(ProjectRepository.class, new SqlProjectRepository());
        InstanceUrl.init(app.config().appBaseURL);
    }

    @Override
    public void routes(App app, Router.Group api, Router.Group root) {
        api.get("/projects", AppAuth.USE_APP_AUTH, ProjectController::listProjects);
        api.post("/projects", AppAuth.USE_APP_AUTH, Access.REQUIRE_PROJECT_ACCESS, ProjectController::createProject);
        api.post("/projects/batch", AppAuth.USE_APP_AUTH, Transactional.TRANSACTIONAL, ProjectController::batchCreateProjects);
        api.put("/projects", AppAuth.USE_APP_AUTH, Access.REQUIRE_PROJECT_ACCESS, Access.REQUIRE_WRITE_ACCESS, ProjectController::updateProject);
        api.delete("/projects", AppAuth.USE_APP_AUTH, Access.REQUIRE_PROJECT_ACCESS, Access.REQUIRE_WRITE_ACCESS, ProjectController::deleteProject);
        api.post("/projects/source-map-token", AppAuth.USE_APP_AUTH, Access.REQUIRE_PROJECT_ACCESS, Access.REQUIRE_WRITE_ACCESS, ProjectController::generateSourceMapToken);
    }
}
