//! Metrics: what charts read of them, which ones a project has, and what is known about each.

mod discover;
mod distributions;
mod exemplars;
mod points;
mod query;

use std::{collections::BTreeMap, sync::Arc};

use axum::{
    Json, Router,
    extract::State,
    routing::{get, post, put},
};
use chrono::{DateTime, TimeDelta, Utc};
use rusqlite::{OptionalExtension, params};
use serde::{Deserialize, Serialize};

pub use query::{MAX_GROUPS, execute};

use crate::{
    app::App,
    controllers::account::Project,
    error::{Result, err, invalid, validation},
    middleware::{
        endpoint::{
            Role::{self, ProjectWriter, User},
            allow,
        },
        extract::Body,
    },
    time::display_date,
};

/// The most bytes a request for metrics may have.
const MAX_REQUEST: usize = 256 << 10;
const MAX_FILTERS: usize = 20;

pub fn routes() -> Router<Arc<App>> {
    Router::new()
        .route(
            "/api/metrics/query",
            post(
                allow(Role::Project, query::read)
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

/// Refuses a range that is reversed or longer than two years.
pub fn validate(from: DateTime<Utc>, to: DateTime<Utc>) -> Result<()> {
    if to < from {
        return Err(validation("to must not be before from"));
    }
    if to - from > TimeDelta::days(731) {
        return Err(validation("the time range must be at most 731 days"));
    }
    Ok(())
}

fn check_filters(count: usize) -> Result<()> {
    if count > MAX_FILTERS {
        let message = format!("a maximum of {MAX_FILTERS} tag filters can be applied per query");
        return Err(validation(&message));
    }
    Ok(())
}

/// The type and the unit of each metric of a project that is registered.
pub(crate) fn registry(app: &App, project: &str) -> Result<BTreeMap<String, (String, String)>> {
    let sql = "SELECT name,metric_type,coalesce(unit,'') FROM metric_registry WHERE project_id=?";
    let db = app.read()?;
    let mut statement = db.prepare_cached(sql)?;
    let metrics = statement.query_map([project], |row| {
        Ok((row.get(0)?, (row.get(1)?, row.get(2)?)))
    })?;
    Ok(metrics.collect::<rusqlite::Result<_>>()?)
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

#[derive(Serialize)]
#[serde(rename_all = "camelCase")]
struct Registered {
    id: i64,
    project_id: String,
    name: String,
    metric_type: String,
    unit: String,
    description: String,
    created_at: String,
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
    // A distribution stays one: how it is stored does not change.
    let sql = "UPDATE metric_registry SET
            metric_type=CASE WHEN metric_type='histogram' OR ?='' THEN metric_type ELSE ? END,
            unit=coalesce(nullif(?,''),unit),description=?
        WHERE project_id=? AND name=? RETURNING id,metric_type,unit,created_at";
    let args = params![
        kind,
        kind,
        update.unit,
        update.description,
        project.id,
        update.name
    ];
    let mut db = app.db()?;
    let tx = db.transaction()?;
    let registered = tx.query_row(sql, args, |row| {
        Ok(Registered {
            id: row.get(0)?,
            project_id: project.id.clone(),
            name: update.name.clone(),
            metric_type: row.get(1)?,
            unit: row.get::<_, Option<String>>(2)?.unwrap_or_default(),
            description: update.description.clone(),
            created_at: display_date(row.get(3)?),
        })
    });
    let registered = registered
        .optional()?
        .ok_or_else(|| err(404, "metric not found in registry"))?;
    tx.commit()?;
    Ok(Json(registered))
}
