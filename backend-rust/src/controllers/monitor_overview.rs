//! The monitors of every project of an organization.

use std::sync::Arc;

use axum::{
    Json, Router,
    extract::{Path, State},
    routing::get,
};
use serde::Serialize;
use serde_json::{Value, json};

use crate::{
    app::App,
    error::Result,
    middleware::endpoint::{Role, allow},
    models::check_result::{Range, Summary},
    monitoring,
    repositories::transactional::{pages, synthetic_checks},
    synthetics::results,
};

pub fn routes() -> Router<Arc<App>> {
    use Role::Member;
    Router::new()
        .route(
            "/api/organizations/{organizationId}/overview/counts",
            get(allow(Member, counts).agents_read()),
        )
        .route(
            "/api/organizations/{organizationId}/overview/monitors",
            get(allow(Member, monitors).agents_read()),
        )
}

/// What the sidebar shows as badges.
fn counts(State(app): State<Arc<App>>, Path(org): Path<i64>) -> Result<Json<Value>> {
    let db = app.read()?;
    let down = synthetic_checks::down_in_organization(&db, org)?;
    let pages = pages::open_in_organization(&db, org)?;
    Ok(Json(
        json!({"openPagesCount": pages, "downMonitorsCount": down}),
    ))
}

#[derive(Serialize)]
#[serde(rename_all = "camelCase")]
struct Monitor {
    #[serde(flatten)]
    summary: Summary,
    project_name: String,
}

fn monitors(State(app): State<Arc<App>>, Path(org): Path<i64>) -> Result<Json<Value>> {
    let projects = synthetic_checks::projects(&*app.read()?, org)?;
    let mut checks = vec![];
    let mut partial = false;
    for (project, name) in projects {
        let span = format!("org overview monitors: project {project}");
        let summaries = monitoring::spanned(&span, &[], || {
            results::summaries(&app, &project, Range::last(30))
        })
        .or_else(|error| {
            let failure = format!("failed to aggregate check results for project {project}");
            monitoring::capture_error(&failure, &error);
            partial = true;
            results::without_results(&app, &project)
        })?;
        checks.extend(summaries.into_iter().map(|summary| Monitor {
            summary,
            project_name: name.clone(),
        }));
    }
    Ok(Json(json!({"checks": checks, "partial": partial})))
}
