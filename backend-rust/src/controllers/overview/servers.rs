//! The servers of an organization, from what they reported in the last half hour.

use std::{cmp::Reverse, sync::Arc};

use axum::{
    Json,
    extract::{Path, State},
};
use chrono::{DateTime, Duration, Utc};
use serde::Serialize;

use super::incomplete;
use crate::{
    app::App,
    error::Result,
    models::server::Server,
    monitoring,
    repositories::{telemetry::servers, transactional::dashboards},
};

/// The page keeps its list of servers this long after the last one reported, so that an outage of the
/// only server does not take the list away.
const REMEMBERED: Duration = Duration::days(7);

#[derive(Serialize)]
#[serde(rename_all = "camelCase")]
pub(super) struct Servers {
    servers: Vec<Server>,
    had_servers: bool,
    /// Whether those of some project are missing.
    partial: bool,
    refreshed_at: DateTime<Utc>,
}

pub(super) fn list(
    State(app): State<Arc<App>>,
    Path(organization): Path<i64>,
) -> Result<Json<Servers>> {
    let projects = dashboards::agent_projects(&*app.read()?, organization)?;
    let now = Utc::now();
    let mut listed = Vec::new();
    let mut partial = false;
    for project in &projects {
        let id = &project.id;
        let span = format!("org overview servers: project {id}");
        match monitoring::spanned(&span, &[], || servers::hosts(&*app.view(None)?, id, now)) {
            Ok(hosts) => {
                let hosts = hosts.into_iter();
                listed.extend(hosts.filter_map(|(name, host)| host.server(name, project)));
            }
            Err(e) => {
                incomplete(&format!("load server metrics for project {id}"), &e);
                partial = true;
            }
        }
    }
    listed.sort_by_key(|server| Reverse(server.last_reported_at));
    let had_servers =
        !listed.is_empty() || partial || projects.iter().any(|p| reported(&app, &p.id, now));
    Ok(Json(Servers {
        servers: listed,
        had_servers,
        partial,
        refreshed_at: now,
    }))
}

/// Whether a project had servers lately. Yes if that cannot be read, which keeps the list on the page.
fn reported(app: &App, project: &str, now: DateTime<Utc>) -> bool {
    let read = || servers::any_since(&*app.view(None)?, project, now - REMEMBERED);
    read().unwrap_or_else(|e| {
        incomplete(&format!("look for servers of project {project}"), &e);
        true
    })
}
