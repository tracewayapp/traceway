//! Metrics: what charts read of them, which ones a project has, and what is known about each.

mod discover;
mod exemplars;

use std::sync::Arc;

use axum::{
    Json, Router,
    extract::State,
    routing::{get, post, put},
};
use serde::Deserialize;
use serde_json::Value;

use crate::{
    app::App,
    error::{Result, err, invalid},
    middleware::{
        endpoint::{
            Role::{self, ProjectWriter, User},
            allow,
        },
        extract::Body,
    },
    models::{metric::Registered, project::Project},
    repositories::transactional::metric_registry::{self, Change},
    services::metric_query::{self, Request},
};

/// The most bytes a request for metrics may have.
const MAX_REQUEST: usize = 256 << 10;

pub fn routes() -> Router<Arc<App>> {
    Router::new()
        .route(
            "/api/metrics/query",
            post(
                allow(Role::Project, read)
                    .agents_read()
                    .body_limit(MAX_REQUEST),
            ),
        )
        .route(
            "/api/metrics/exemplars",
            post(allow(Role::Project, exemplars::list).body_limit(MAX_REQUEST)),
        )
        .route(
            "/api/metrics/discover",
            get(allow(Role::Project, discover::metrics).agents_read()),
        )
        .route(
            "/api/metrics/discover/tags",
            get(allow(Role::Project, discover::tags).agents_read()),
        )
        .route(
            "/api/metrics/discover/instances",
            get(allow(Role::Project, discover::instances).agents_read()),
        )
        .route(
            "/api/metrics/discover/org",
            get(allow(User, discover::organization).agents_read()),
        )
        .route("/api/metrics/registry", put(allow(ProjectWriter, update)))
}

fn read(
    State(app): State<Arc<App>>,
    project: Project,
    Body(request): Body<Request>,
) -> Result<Json<Value>> {
    metric_query::answer(&app, &project.id, &request, false).map(Json)
}

#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
struct Update {
    #[serde(default)]
    name: String,
    #[serde(default)]
    metric_type: String,
    #[serde(default)]
    unit: String,
    #[serde(default)]
    description: String,
}

fn update(
    State(app): State<Arc<App>>,
    project: Project,
    Body(update): Body<Update>,
) -> Result<Json<Registered>> {
    if update.name.is_empty() {
        return Err(invalid());
    }
    let kind = update.metric_type;
    if !matches!(kind.as_str(), "" | "gauge" | "counter") {
        return Err(err(400, "metricType must be 'gauge' or 'counter'"));
    }
    let change = Change {
        kind: &kind,
        unit: &update.unit,
        description: &update.description,
    };
    let mut db = app.db()?;
    let tx = db.transaction()?;
    let registered = metric_registry::update(&tx, &project.id, &update.name, &change)?
        .ok_or_else(|| err(404, "metric not found in registry"))?;
    tx.commit()?;
    Ok(Json(registered))
}
