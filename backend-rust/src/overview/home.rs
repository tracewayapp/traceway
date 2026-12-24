//! The home page of a project: its latest issues and its worst endpoints.

use std::{
    sync::Arc,
    time::{Duration, Instant},
};

use axum::{Json, extract::State};
use chrono::{DateTime, TimeDelta, Utc};
use serde::Serialize;
use serde_json::{Value, json};

use crate::{
    account::Project, app::App, date, display_date, error::Result, groups, issues, monitoring,
    stamp, telemetry,
};

/// How long after it was created an organization is shown the setup guide.
const GUIDED: TimeDelta = TimeDelta::hours(72);

#[derive(Serialize)]
#[serde(rename_all = "camelCase")]
pub(super) struct Home {
    recent_issues: Vec<Value>,
    worst_endpoints: Vec<Value>,
    /// Without data the page is the setup guide.
    has_data: bool,
}

pub(super) fn read(State(app): State<Arc<App>>, project: Project) -> Result<Json<Home>> {
    monitoring::request_attr("project_id", &project.id);
    let now = Utc::now();
    let recent_issues = recent_issues(&app, &project.id, now)?;
    let _failing = monitoring::error_context("error loading worst endpoints");
    let worst_endpoints = monitoring::spanned("loading worst endpoints", &[], || {
        groups::worst(&app, &project.id, now - TimeDelta::days(1), now)
    })?;
    let worst_endpoints = items(worst_endpoints);
    let has_data =
        !recent_issues.is_empty() || !worst_endpoints.is_empty() || is_set_up(&app, &project, now)?;
    Ok(Json(Home {
        recent_issues,
        worst_endpoints,
        has_data,
    }))
}

fn recent_issues(app: &App, project: &str, now: DateTime<Utc>) -> Result<Vec<Value>> {
    let _failing = monitoring::error_context("error loading recent issues");
    let search = json!({
        "fromDate": now - TimeDelta::days(1),
        "toDate": now,
        "pagination": {"page": 1, "pageSize": 10},
        "orderBy": "last_seen",
        "searchType": "issues",
    });
    let search = search.to_string();
    let mut found = monitoring::spanned("loading recent issues", &[], || {
        issues::list(
            app,
            "exception-stack-traces",
            search.as_bytes(),
            project,
            false,
        )
    })?;
    let mut issues = items(found["data"].take());
    for issue in issues.iter_mut().filter_map(Value::as_object_mut) {
        issue.shift_remove("hourlyTrend");
    }
    Ok(issues)
}

fn items(list: Value) -> Vec<Value> {
    match list {
        Value::Array(items) => items,
        _ => Vec::new(),
    }
}

/// Whether a project with nothing to show for the last day is past its setup.
fn is_set_up(app: &App, project: &Project, now: DateTime<Utc>) -> Result<bool> {
    let _checking = monitoring::span("checking project data");
    let created: String = app.read()?.query_row(
        "SELECT created_at FROM organizations WHERE id=?",
        [project.org],
        |row| row.get(0),
    )?;
    if date(&display_date(created))? <= now - GUIDED {
        return Ok(true);
    }
    // A failed check must not replace a working home page with the setup guide.
    Ok(has_stored(app, &project.id, now).unwrap_or_else(|e| {
        let id = &project.id;
        let context = format!("dashboard overview: checking whether project {id} has data");
        monitoring::capture_error(&context, &e.message());
        true
    }))
}

/// Whether the project reported anything in the days its setup guide may show.
fn has_stored(app: &App, project: &str, now: DateTime<Utc>) -> Result<bool> {
    let db = app.view(Some(Instant::now() + Duration::from_secs(10)))?;
    for (table, name) in [
        ("endpoints_v2", "dashboard.count_endpoints"),
        ("exceptions_v2", "dashboard.count_exceptions"),
    ] {
        let _counting = monitoring::span(name);
        let sql = format!(
            "SELECT 1 FROM {table} WHERE project_id=? AND recorded_at BETWEEN ? AND ? LIMIT 1"
        );
        let args = [project.to_owned(), stamp(now - GUIDED), stamp(now)];
        let found = !telemetry::collect(&db, &sql, args, |_| Ok(()))?.is_empty();
        monitoring::attr("dashboard.found", &found.to_string());
        if found {
            return Ok(true);
        }
    }
    Ok(false)
}
