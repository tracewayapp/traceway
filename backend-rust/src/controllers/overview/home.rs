//! The home page of a project: its latest issues and its worst endpoints.

use std::{
    sync::Arc,
    time::{Duration, Instant},
};

use axum::{Json, extract::State};
use chrono::{DateTime, TimeDelta, Utc};
use serde::Serialize;
use serde_json::Value;

use crate::{
    app::App,
    db::telemetry,
    error::Result,
    models::{
        issue::{Issue, IssueFilter},
        page::Page,
        project::Project,
        run::Kind,
    },
    monitoring,
    repositories::telemetry::{issues, run_groups},
    time::{date, display_date, stamp},
};

/// How long after it was created an organization is shown the setup guide.
const GUIDED: TimeDelta = TimeDelta::hours(72);

#[derive(Serialize)]
#[serde(rename_all = "camelCase")]
pub(super) struct Home {
    recent_issues: Vec<Issue>,
    worst_endpoints: Vec<Value>,
    /// Without data the page is the setup guide.
    has_data: bool,
}

pub(super) fn read(State(app): State<Arc<App>>, project: Project) -> Result<Json<Home>> {
    monitoring::request_attr("project_id", &project.id);
    let now = Utc::now();
    let recent_issues = recent_issues(&app, &project.id, now)?;
    let worst_endpoints = monitoring::spanned("loading worst endpoints", &[], || {
        let from = now - TimeDelta::days(1);
        let worst = run_groups::worst(&*app.view(None)?, &project.id, from, now)?;
        let worst = worst
            .into_iter()
            .map(|group| group.into_json(Kind::Endpoint));
        worst.collect::<Result<Vec<_>>>()
    })?;
    let has_data =
        !recent_issues.is_empty() || !worst_endpoints.is_empty() || is_set_up(&app, &project, now)?;
    Ok(Json(Home {
        recent_issues,
        worst_endpoints,
        has_data,
    }))
}

fn recent_issues(app: &App, project: &str, now: DateTime<Utc>) -> Result<Vec<Issue>> {
    let filter = IssueFilter {
        from_date: now - TimeDelta::days(1),
        to_date: now,
        order_by: "last_seen".into(),
        search: String::new(),
        search_type: "issues".into(),
        include_archived: false,
        pagination: Page::new(1, 10),
    };
    monitoring::spanned("loading recent issues", &[], || {
        let (groups, _) = issues::list(&*app.view(None)?, project, &filter, 10, 0)?;
        Ok(groups)
    })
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
        monitoring::capture_error(&context, &e);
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
