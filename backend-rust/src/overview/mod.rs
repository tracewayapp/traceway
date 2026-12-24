//! What is going on: in a project, over all projects of an organization, and in this server itself.

mod charts;
mod health;
mod home;
mod incidents;
mod issues;
mod monitors;
mod servers;

use std::{collections::BTreeMap, sync::Arc};

use axum::{
    Json, Router,
    extract::{Path, State},
    routing::{get, post},
};
use chrono::{DateTime, Utc};
use serde::Serialize;
use serde_json::{Value, json};

pub use health::{Health, snapshot as health_snapshot};

use crate::{
    Connection,
    app::App,
    auth::Identity,
    error::{Error, Result, err, validation},
    http::{
        Call,
        endpoint::{
            Role::{Member, Project},
            allow, public,
        },
    },
    monitor::paging,
    monitoring,
};

pub fn routes() -> Router<Arc<App>> {
    Router::new()
        .route(
            "/api/dashboard",
            get(allow(Project, charts::dashboard).agents_read()),
        )
        .route(
            "/api/dashboard/overview",
            get(allow(Project, home::read).agents_read()),
        )
        .route("/api/stats", post(allow(Project, charts::totals)))
        .route(
            "/api/metrics/application",
            get(allow(Project, charts::application).agents_read()),
        )
        .route(
            "/api/metrics/stats",
            get(allow(Project, charts::requests).agents_read()),
        )
        .route(
            "/api/metrics/server",
            get(allow(Project, charts::server).agents_read()),
        )
        .route(
            "/api/organizations/{organizationId}/overview/servers",
            get(allow(Member, servers::list).agents_read()),
        )
        .route(
            "/api/organizations/{organizationId}/overview/issues",
            post(allow(Member, issues::list).agents_read()),
        )
        .route(
            "/api/organizations/{organizationId}/overview/monitors",
            get(allow(Member, monitors::list).agents_read()),
        )
        .route(
            "/api/organizations/{organizationId}/overview/incidents",
            post(allow(Member, incidents::list).agents_read()),
        )
        .route(
            "/api/organizations/{organizationId}/overview/pages",
            post(allow(Member, pages).agents_read()),
        )
        .route(
            "/api/organizations/{organizationId}/overview/counts",
            get(allow(Member, counts).agents_read()),
        )
        .route("/api/health/deep", get(public(health::read)))
}

fn pages(State(app): State<Arc<App>>, user: Identity, call: Call) -> Result<Json<Value>> {
    // Only a change of a page can conflict with another.
    paging::handle(&app, &call, &user)?
        .map(Json)
        .map_err(|_| err(409, ""))
}

fn counts(State(app): State<Arc<App>>, Path(organization): Path<i64>) -> Result<Json<Value>> {
    let db = app.read()?;
    let count = |sql| db.query_row(sql, [organization], |row| row.get::<_, i64>(0));
    let down = count(
        "SELECT count(*) FROM synthetic_checks c JOIN projects p ON p.id=c.project_id
        WHERE p.organization_id=? AND c.enabled=true AND c.current_status='down'",
    )?;
    let open = count("SELECT count(*) FROM pages WHERE organization_id=? AND status='open'")?;
    Ok(Json(
        json!({"downMonitorsCount": down, "openPagesCount": open}),
    ))
}

/// The ids and names of the projects of an organization, by name.
fn projects(db: &Connection, organization: i64) -> Result<Vec<(String, String)>> {
    let mut statement =
        db.prepare("SELECT id,name FROM projects WHERE organization_id=? ORDER BY name")?;
    let projects = statement.query_map([organization], |row| Ok((row.get(0)?, row.get(1)?)))?;
    Ok(projects.collect::<rusqlite::Result<_>>()?)
}

/// Reports that `what` could not be read, for an answer that goes on without it.
fn incomplete(what: &str, error: &Error) {
    monitoring::capture_error(&format!("failed to {what}"), &error.message());
}

fn check_range(from: DateTime<Utc>, to: DateTime<Utc>) -> Result<()> {
    if to < from {
        let message = "The end of the range must not be before its start";
        return Err(validation(message));
    }
    Ok(())
}

/// A mean of values, some of which may stand for several.
#[derive(Clone, Copy, Default)]
struct Average {
    sum: f64,
    count: i64,
}

impl Average {
    fn of(value: f64) -> Self {
        Self {
            sum: value,
            count: 1,
        }
    }

    fn add(&mut self, value: f64, count: i64) {
        self.sum += value * count as f64;
        self.count += count;
    }

    fn get(&self) -> f64 {
        self.sum / self.count.max(1) as f64
    }
}

/// Averages by the second their interval starts at.
type Points = BTreeMap<i64, Average>;

#[derive(Serialize)]
struct Point {
    timestamp: Option<DateTime<Utc>>,
    value: f64,
}

fn trend(points: &Points) -> Vec<Point> {
    let points = points.iter().map(|(&at, average)| Point {
        timestamp: DateTime::from_timestamp(at, 0),
        value: average.get(),
    });
    points.collect()
}
