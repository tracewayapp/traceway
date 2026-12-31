//! What the runs of the monitors found: their history, charts and uptime.

use std::sync::Arc;

use axum::{
    Json, Router,
    extract::{Path, State},
    routing::post,
};
use serde::Deserialize;
use serde_json::{Value, json};

use crate::{
    app::App,
    error::{Result, err, internal},
    middleware::{
        endpoint::{Role, allow},
        extract::Body,
    },
    models::{
        check_result::{Range, Run, Status},
        page::{Page, Paginated},
        project::Project,
    },
    repositories::telemetry::check_results,
    synthetics::results,
};

pub fn routes() -> Router<Arc<App>> {
    use Role::Project;
    Router::new()
        .route(
            "/api/synthetics/checks/{id}/results",
            post(allow(Project, history).agents_read()),
        )
        .route(
            "/api/synthetics/checks/{id}/series",
            post(allow(Project, chart).agents_read()),
        )
        .route(
            "/api/synthetics/overview",
            post(allow(Project, overview).agents_read()),
        )
}

#[derive(Deserialize)]
struct History {
    #[serde(flatten)]
    range: Range,
    #[serde(default)]
    status: String,
    pagination: Page,
}

fn history(
    State(app): State<Arc<App>>,
    project: Project,
    Path(id): Path<i64>,
    Body(input): Body<History>,
) -> Result<Json<Paginated<Run>>> {
    let page = input.pagination.check()?;
    let status: Status = serde_json::from_value(Value::String(input.status))
        .map_err(|_| err(400, "Invalid status filter"))?;
    let (from, to) = input.range.bounds();
    let (data, total) = check_results::list(
        &*app.view(None)?,
        (&project.id, id),
        (&from, &to),
        status,
        page,
    )?;
    Ok(Json(Paginated {
        data,
        pagination: page.of(usize::try_from(total).map_err(internal)?),
    }))
}

#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
struct Chart {
    #[serde(flatten)]
    range: Range,
    #[serde(default)]
    interval_minutes: i64,
}

fn chart(
    State(app): State<Arc<App>>,
    project: Project,
    Path(id): Path<i64>,
    Body(input): Body<Chart>,
) -> Result<Json<Value>> {
    let minutes = match input.interval_minutes {
        ..1 => 5,
        minutes => minutes.min(1440),
    };
    let (from, to) = input.range.bounds();
    let series =
        check_results::series(&*app.view(None)?, (&project.id, id), (&from, &to), minutes)?;
    Ok(Json(json!({"series": series})))
}

fn overview(
    State(app): State<Arc<App>>,
    project: Project,
    Body(range): Body<Range>,
) -> Result<Json<Value>> {
    let checks = results::summaries(&app, &project.id, range)?;
    Ok(Json(json!({"checks": checks})))
}
