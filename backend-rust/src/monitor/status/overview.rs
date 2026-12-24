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
    http::endpoint::{Role, allow},
    monitor::{
        paging,
        results::{Range, Summary},
    },
    monitoring,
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
    let down: i64 = db.query_row(
        "SELECT count(*) FROM synthetic_checks c JOIN projects p ON p.id=c.project_id
        WHERE p.organization_id=? AND c.enabled=true AND c.current_status='down'",
        [org],
        |row| row.get(0),
    )?;
    let pages = paging::open_in_organization(&db, org)?;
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
    let projects = app
        .read()?
        .prepare(
            "SELECT id,name FROM projects p WHERE organization_id=?
            AND EXISTS(SELECT 1 FROM synthetic_checks c WHERE c.project_id=p.id) ORDER BY name",
        )?
        .query_map([org], |row| Ok((row.get(0)?, row.get(1)?)))?
        .collect::<rusqlite::Result<Vec<(String, String)>>>()?;
    let mut checks = vec![];
    let mut partial = false;
    for (project, name) in projects {
        let span = format!("org overview monitors: project {project}");
        let summaries =
            monitoring::spanned(&span, &[], || Summary::all(&app, &project, Range::last(30)))
                .or_else(|error| {
                    let failure =
                        format!("failed to aggregate check results for project {project}");
                    monitoring::capture_error(&failure, error.message());
                    partial = true;
                    Summary::without_results(&app, &project)
                })?;
        checks.extend(summaries.into_iter().map(|summary| Monitor {
            summary,
            project_name: name.clone(),
        }));
    }
    Ok(Json(json!({"checks": checks, "partial": partial})))
}
