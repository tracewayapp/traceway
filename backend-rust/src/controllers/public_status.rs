//! The status page as everybody sees it. What went wrong inside stays out of it.

use std::{sync::Arc, time::Duration};

use axum::{
    Router,
    extract::{Path, State},
    http::header,
    response::IntoResponse,
    routing::get,
};
use chrono::{DateTime, TimeDelta, Utc};
use serde::Serialize;

use super::status_pages::image_type;
use crate::{
    Connection,
    app::App,
    error::{Error, Result, err, internal},
    middleware::endpoint::public,
    models::{
        check_incident::Entry,
        check_result::{Bucket, Range},
        status_page::StatusPage,
        synthetic_check::{Check, Kind},
    },
    repositories::{
        telemetry::check_results,
        transactional::{check_incidents, incident_updates, status_pages, synthetic_checks},
    },
    storage,
};

const DAYS: i64 = 90;
const MAX_INCIDENTS: usize = 30;
const MAX_CHECK_INCIDENTS: usize = 20;

pub fn routes() -> Router<Arc<App>> {
    Router::new()
        .route("/api/status/{slug}", get(public(show).per_ip(30)))
        .route("/api/status/{slug}/logo", get(public(logo).per_ip(60)))
}

/// A private page is as unknown as one that does not exist.
fn missing() -> Error {
    err(404, "Status page not found")
}

fn find(db: &Connection, slug: &str) -> Result<StatusPage> {
    status_pages::public(db, slug)?.ok_or_else(missing)
}

fn logo(State(app): State<Arc<App>>, Path(slug): Path<String>) -> Result<impl IntoResponse> {
    let page = find(&*app.read()?, &slug)?;
    if page.logo_key.is_empty() {
        return Err(missing());
    }
    let logo = storage::read(&page.logo_key).map_err(|_| missing())?;
    let kind = image_type(&logo).ok_or_else(missing)?;
    let headers = [
        (header::CONTENT_TYPE, kind),
        (header::CACHE_CONTROL, "public, max-age=300"),
    ];
    Ok((headers, logo))
}

#[derive(Serialize)]
#[serde(rename_all = "camelCase")]
struct PublicPage {
    name: String,
    description: String,
    has_logo: bool,
    checks: Vec<Monitor>,
    past_incidents: Vec<PastIncident>,
    generated_at: DateTime<Utc>,
}

#[derive(Serialize)]
#[serde(rename_all = "camelCase")]
struct Monitor {
    name: String,
    check_type: Kind,
    status: String,
    /// `None` when it has not run.
    uptime_pct: Option<f64>,
    days: Vec<Bucket>,
    incidents: Vec<Outage>,
}

#[derive(Serialize)]
#[serde(rename_all = "camelCase")]
struct Outage {
    started_at: String,
    resolved_at: Option<String>,
}

#[derive(Serialize)]
#[serde(rename_all = "camelCase")]
struct PastIncident {
    title: String,
    started_at: String,
    resolved_at: Option<String>,
    updates: Vec<PublicUpdate>,
}

#[derive(Serialize)]
#[serde(rename_all = "camelCase")]
struct PublicUpdate {
    status: String,
    message: String,
    created_at: String,
}

impl PastIncident {
    fn read(db: &Connection, entry: &Entry) -> Result<Self> {
        let incident = &entry.incident;
        let title = if incident.title.is_empty() {
            format!(
                "{} is down",
                entry.check_name.as_deref().unwrap_or_default()
            )
        } else {
            incident.title.clone()
        };
        let updates = incident_updates::list(db, incident.id)?.into_iter();
        let updates = updates.map(|update| PublicUpdate {
            status: update.status,
            message: update.message,
            created_at: update.created_at,
        });
        Ok(Self {
            title,
            started_at: incident.started_at.clone(),
            resolved_at: incident.resolved_at.clone(),
            updates: updates.collect(),
        })
    }
}

impl Monitor {
    fn read(app: &App, check: Check, incidents: &[Entry]) -> Result<Self> {
        let key = (check.project_id.as_str(), check.id);
        let (from, to) = Range::last(DAYS).bounds();
        let mut days = check_results::series(&*app.view(None)?, key, (&from, &to), 24 * 60)?;
        let up: i64 = days.iter().map(|day| day.up).sum();
        let measured: i64 = days.iter().map(|day| day.total - day.missed).sum();
        // How fast the site answers is nobody's business.
        for day in &mut days {
            day.avg_latency_ms = 0.;
            day.max_latency_ms = 0.;
        }
        let own = incidents
            .iter()
            .map(|entry| &entry.incident)
            .filter(|incident| incident.check_id == Some(check.id));
        let outages = own.take(MAX_CHECK_INCIDENTS).map(|incident| Outage {
            started_at: incident.started_at.clone(),
            resolved_at: incident.resolved_at.clone(),
        });
        Ok(Self {
            incidents: outages.collect(),
            uptime_pct: (measured > 0).then(|| 100. * up as f64 / measured as f64),
            days,
            status: if check.enabled {
                check.current_status
            } else {
                "unknown".into()
            },
            name: check.name,
            check_type: check.check_type,
        })
    }
}

/// How long an outage can go unseen here, against what the visitors of one would cost.
pub const HOLDS: Duration = Duration::from_secs(30);

/// To be called once a change to these pages, or to what they show, is committed.
pub fn changed<'a>(app: &App, pages: impl IntoIterator<Item = &'a StatusPage>) {
    for page in pages {
        app.status_pages.forget(&page.slug);
    }
}

fn show(State(app): State<Arc<App>>, Path(slug): Path<String>) -> Result<impl IntoResponse> {
    let slug = slug.to_lowercase();
    let page = app.status_pages.get(&slug, || {
        let page = build(&app, &slug)?;
        Ok(serde_json::to_vec(&page).map_err(internal)?.into())
    })?;
    Ok(([(header::CONTENT_TYPE, "application/json")], page))
}

fn build(app: &App, slug: &str) -> Result<PublicPage> {
    let now = Utc::now();
    let db = app.read()?;
    let page = find(&db, slug)?;
    let mut incidents =
        check_incidents::recent(&db, page.organization_id, now - TimeDelta::days(DAYS))?;
    incidents.retain(|entry| entry.is_on(&page));
    let past_incidents = incidents
        .iter()
        .take(MAX_INCIDENTS)
        .map(|entry| PastIncident::read(&db, entry))
        .collect::<Result<_>>()?;
    let checks = synthetic_checks::of_organization(&db, page.organization_id, page.checks())?;
    drop(db);
    let checks = checks
        .into_iter()
        .map(|check| Monitor::read(app, check, &incidents))
        .collect::<Result<_>>()?;
    Ok(PublicPage {
        has_logo: !page.logo_key.is_empty(),
        name: page.name,
        description: page.description,
        checks,
        past_incidents,
        generated_at: now,
    })
}
