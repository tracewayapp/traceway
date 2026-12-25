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
    error::Result,
    models::{
        issue::{Issue, IssueFilter},
        page::Page,
        project::Project,
        run::Kind,
    },
    monitoring,
    repositories::{
        telemetry::{activity, issues, run_groups},
        transactional::organizations,
    },
    time::date,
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
    let created = organizations::created_at(&*app.read()?, project.org)?;
    if date(&created)? <= now - GUIDED {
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
    activity::any(&db, project, now - GUIDED, now)
}
