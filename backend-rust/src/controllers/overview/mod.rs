//! What is going on: in a project, over all projects of an organization, and in this server itself.

mod charts;
mod explore;
mod health;
mod home;
mod issues;
mod servers;

use std::{collections::BTreeMap, sync::Arc};

use axum::{
    Router,
    routing::{get, post},
};
use chrono::{DateTime, Utc};
use serde::Serialize;

pub use health::{Health, snapshot as health_snapshot};

use crate::{
    Connection,
    app::App,
    error::{Error, Result, validation},
    middleware::endpoint::{
        Role::{Member, Project},
        allow, public,
    },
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
            "/api/organizations/{organizationId}/overview/logs",
            post(allow(Member, explore::logs)),
        )
        .route(
            "/api/organizations/{organizationId}/overview/logs/histogram",
            post(allow(Member, explore::logs_histogram)),
        )
        .route(
            "/api/organizations/{organizationId}/overview/traces",
            post(allow(Member, explore::traces)),
        )
        .route(
            "/api/organizations/{organizationId}/overview/service-map",
            post(allow(Member, explore::service_map)),
        )
        .route("/api/health/deep", get(public(health::read)))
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
    monitoring::capture_error(&format!("failed to {what}"), error);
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
