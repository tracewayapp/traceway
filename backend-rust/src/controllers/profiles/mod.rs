//! Profiles: where a program spends its time and memory, as samples of its stacks.

mod graph;
mod read;
mod series;

use std::sync::Arc;

use axum::{Router, routing::post};

use crate::{
    app::App,
    error::{Result, err},
    middleware::endpoint::{Role::Project, allow},
    models::profile::{Samples, Selection},
    profiling::project,
};

pub fn routes() -> Router<Arc<App>> {
    Router::new()
        .route(
            "/api/profiles/grouped",
            post(allow(Project, read::grouped).agents_read()),
        )
        .route(
            "/api/profiles/types",
            post(allow(Project, read::types).agents_read()),
        )
        .route(
            "/api/profiles/dimensions",
            post(allow(Project, read::dimensions).agents_read()),
        )
        .route(
            "/api/profiles/labels",
            post(allow(Project, read::labels).agents_read()),
        )
        .route(
            "/api/profiles/flamegraph",
            post(allow(Project, graph::flame).agents_read()),
        )
        .route(
            "/api/profiles/top",
            post(allow(Project, graph::top).agents_read()),
        )
        .route("/api/profiles/pprof", post(allow(Project, graph::download)))
        .route(
            "/api/profiles/series",
            post(allow(Project, series::read).agents_read()),
        )
        .route(
            "/api/profiles/series/breakdown",
            post(allow(Project, series::breakdown).agents_read()),
        )
}

impl Selection {
    fn check(&self) -> Result<()> {
        if self.service_name.is_empty() || self.kind.is_empty() {
            return Err(err(400, "serviceName and type are required"));
        }
        Ok(())
    }
}

impl Samples {
    fn check(&self, app: &App, id: &str) -> Result<()> {
        self.of.check()?;
        let (_, allowed) = project(app, id)?;
        if !self.labels.keys().all(|key| allowed.contains(key)) {
            let message = "label filter key is not in the project's profile label allowlist";
            return Err(err(400, message));
        }
        if [&self.app_version, &self.server_name]
            .iter()
            .any(|name| name.chars().count() > 200)
        {
            let message = "appVersion and serverName must be at most 200 characters";
            return Err(err(400, message));
        }
        Ok(())
    }
}
