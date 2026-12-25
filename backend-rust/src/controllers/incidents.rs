//! Incidents: outages that monitors found, and those that somebody recorded on a status page.

use std::sync::Arc;

use axum::{
    Json, Router,
    extract::{Path, State},
    http::StatusCode,
    routing::{delete, get, post, put},
};
use chrono::{DateTime, TimeDelta, Utc};
use serde::{Deserialize, Serialize};
use serde_json::{Value, json};

use super::{public_status, status_pages};
use crate::{
    Connection, Transaction,
    app::App,
    error::{Result, err, validation},
    middleware::{
        auth::Identity,
        endpoint::{Role, allow},
        extract::{Body, Query},
    },
    models::{
        check_incident::{Entry, Incident},
        incident_update::IncidentUpdate,
        page::{Page, Paginated},
    },
    repositories::transactional::{
        self,
        check_incidents::{self, Of},
        incident_updates,
    },
    time::{date, now, stamp},
};

const MAX_TITLE: usize = 200;
const MAX_MESSAGE: usize = 2000;

pub fn routes() -> Router<Arc<App>> {
    use Role::{Admin, Member};
    Router::new()
        .route(
            "/api/organizations/{organizationId}/incidents",
            get(allow(Member, recent).agents_read()),
        )
        .route(
            "/api/organizations/{organizationId}/incidents/{incidentId}",
            put(allow(Admin, update)).delete(allow(Admin, remove)),
        )
        .route(
            "/api/organizations/{organizationId}/incidents/{incidentId}/updates",
            get(allow(Member, timeline).agents_read()).post(allow(Admin, post_update)),
        )
        .route(
            "/api/organizations/{organizationId}/incidents/{incidentId}/updates/{updateId}",
            delete(allow(Admin, remove_update)),
        )
        .route(
            "/api/organizations/{organizationId}/status-pages/{id}/incidents",
            get(allow(Member, of_page).agents_read()).post(allow(Admin, record)),
        )
        .route(
            "/api/organizations/{organizationId}/overview/incidents",
            post(allow(Member, search).agents_read()),
        )
}

fn find(db: &Connection, org: i64, id: i64) -> Result<Incident> {
    check_incidents::find(db, org, id)?.ok_or_else(|| err(404, "Incident not found"))
}

fn recent(State(app): State<Arc<App>>, Path(org): Path<i64>) -> Result<Json<Value>> {
    let since = Utc::now() - TimeDelta::days(90);
    let incidents = check_incidents::recent(&*app.read()?, org, since)?;
    Ok(Json(json!({"incidents": incidents})))
}

#[derive(Serialize)]
#[serde(rename_all = "camelCase")]
struct PageIncidents {
    #[serde(flatten)]
    incidents: Paginated<Entry>,
    status_page: Value,
}

fn of_page(
    State(app): State<Arc<App>>,
    Path((org, id)): Path<(i64, i64)>,
    query: Query,
) -> Result<Json<PageIncidents>> {
    let pagination = Page::from_query(query.text("page"), query.text("pageSize"));
    let db = app.read()?;
    let page = status_pages::find(&db, org, id)?;
    let (data, total) = check_incidents::list(&db, org, Of::StatusPage(&page), pagination)?;
    Ok(Json(PageIncidents {
        incidents: Paginated {
            data,
            pagination: pagination.of(total),
        },
        status_page: json!({"id": page.id, "name": page.name}),
    }))
}

#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
struct Search {
    #[serde(default)]
    search: String,
    from_date: Option<DateTime<Utc>>,
    to_date: Option<DateTime<Utc>>,
    pagination: Page,
}

/// The incidents of an organization that lie in a range at least in part.
fn search(
    State(app): State<Arc<App>>,
    Path(org): Path<i64>,
    Body(input): Body<Search>,
) -> Result<Json<Paginated<Entry>>> {
    let page = input.pagination.check()?;
    let (from, to) = (input.from_date, input.to_date);
    if from.zip(to).is_some_and(|(from, to)| to < from) {
        return Err(validation(
            "The end of the range must not be before its start",
        ));
    }
    let of = Of::Range {
        search: &input.search.to_lowercase(),
        from,
        to,
    };
    let (data, total) = check_incidents::list(&*app.read()?, org, of, page)?;
    Ok(Json(Paginated {
        data,
        pagination: page.of(total),
    }))
}

fn timeline(State(app): State<Arc<App>>, Path((org, id)): Path<(i64, i64)>) -> Result<Json<Value>> {
    let db = app.read()?;
    let incident = find(&db, org, id)?;
    let updates = incident_updates::list(&db, id)?;
    Ok(Json(json!({"incident": incident, "updates": updates})))
}

fn check_title(title: &str) -> Result<()> {
    if title.chars().count() > MAX_TITLE {
        return Err(validation("Title must be 200 characters or fewer."));
    }
    Ok(())
}

fn check_message(message: &str) -> Result<()> {
    if message.chars().count() > MAX_MESSAGE {
        return Err(validation("Message must be 2000 characters or fewer."));
    }
    Ok(())
}

fn check_order(start: DateTime<Utc>, end: Option<DateTime<Utc>>) -> Result<()> {
    if end.is_some_and(|end| end < start) {
        return Err(validation("Resolved at must not be before started at."));
    }
    Ok(())
}

/// A time a form sent, or `None` for an empty field.
fn time(text: &str, name: &str) -> Result<Option<DateTime<Utc>>> {
    if text.is_empty() {
        return Ok(None);
    }
    let time = DateTime::parse_from_rfc3339(text)
        .map_err(|_| validation(&format!("{name} must be an RFC 3339 timestamp.")))?;
    Ok(Some(time.to_utc()))
}

#[derive(Deserialize)]
#[serde(default, rename_all = "camelCase")]
#[derive(Default)]
struct Record {
    title: String,
    started_at: String,
    resolved_at: String,
    message: String,
}

/// Commits a change that the public status pages of the organization show at once.
fn commit(app: &App, tx: Transaction<'_>, org: i64) -> Result<()> {
    let pages = transactional::status_pages::list(&tx, org)?;
    tx.commit()?;
    public_status::changed(app, &pages);
    Ok(())
}

/// Records an outage that no monitor saw.
fn record(
    State(app): State<Arc<App>>,
    user: Identity,
    Path((org, page)): Path<(i64, i64)>,
    Body(input): Body<Record>,
) -> Result<(StatusCode, Json<Incident>)> {
    let title = input.title.trim();
    if title.is_empty() {
        return Err(validation("Title is required."));
    }
    check_title(title)?;
    let start = time(&input.started_at, "Started at")?.unwrap_or_else(Utc::now);
    let end = time(&input.resolved_at, "Resolved at")?;
    check_order(start, end)?;
    let message = input.message.trim();
    check_message(message)?;

    let mut db = app.db()?;
    let tx = db.transaction()?;
    status_pages::find(&tx, org, page)?;
    let id = check_incidents::insert_recorded(&tx, page, title, start, end)?;
    let (status, at) = match end {
        Some(end) => ("resolved", end),
        None => ("investigating", start),
    };
    incident_updates::insert(&tx, id, user.id, (status, message), &stamp(at))?;
    let incident = find(&tx, org, id)?;
    commit(&app, tx, org)?;
    Ok((StatusCode::CREATED, Json(incident)))
}

#[derive(Default, Deserialize)]
#[serde(default, rename_all = "camelCase")]
struct Edit {
    title: String,
    started_at: Option<String>,
    /// Empty for an incident that goes on.
    resolved_at: Option<String>,
}

fn update(
    State(app): State<Arc<App>>,
    user: Identity,
    Path((org, id)): Path<(i64, i64)>,
    Body(input): Body<Edit>,
) -> Result<Json<Incident>> {
    let title = input.title.trim();
    let mut db = app.db()?;
    let tx = db.transaction()?;
    check_incidents::lock(&tx, id)?;
    let old = find(&tx, org, id)?;
    if old.is_manual() && title.is_empty() {
        return Err(validation("Title is required."));
    }
    check_title(title)?;
    if !old.is_manual() && (input.started_at.is_some() || input.resolved_at.is_some()) {
        return Err(validation(
            "Start and resolve times of auto-detected incidents are managed by the monitor.",
        ));
    }
    check_incidents::set_title(&tx, id, title)?;
    if old.is_manual() {
        let start = time(&input.started_at.unwrap_or_default(), "Started at")?;
        let start = start.map_or_else(|| date(&old.started_at), Ok)?;
        let end = match &input.resolved_at {
            Some(end) => time(end, "Resolved at")?,
            None => old.resolved_at.as_deref().map(date).transpose()?,
        };
        check_order(start, end)?;
        check_incidents::set_times(&tx, id, start, end)?;
        let reopened = old.resolved_at.is_some() && end.is_none();
        if reopened {
            incident_updates::insert(&tx, id, user.id, ("investigating", ""), &now())?;
        }
    }
    let incident = find(&tx, org, id)?;
    commit(&app, tx, org)?;
    Ok(Json(incident))
}

fn remove(State(app): State<Arc<App>>, Path((org, id)): Path<(i64, i64)>) -> Result<Json<Value>> {
    let mut db = app.db()?;
    let tx = db.transaction()?;
    check_incidents::lock(&tx, id)?;
    if !find(&tx, org, id)?.is_manual() {
        return Err(validation(
            "Only manually recorded incidents can be deleted.",
        ));
    }
    check_incidents::delete(&tx, id)?;
    commit(&app, tx, org)?;
    Ok(Json(json!({"deleted": true})))
}

#[derive(Default, Deserialize)]
#[serde(default)]
struct NewUpdate {
    status: String,
    message: String,
}

fn post_update(
    State(app): State<Arc<App>>,
    user: Identity,
    Path((org, id)): Path<(i64, i64)>,
    Body(input): Body<NewUpdate>,
) -> Result<(StatusCode, Json<IncidentUpdate>)> {
    let status = input.status.as_str();
    let mut db = app.db()?;
    let tx = db.transaction()?;
    check_incidents::lock(&tx, id)?;
    let incident = find(&tx, org, id)?;
    if !matches!(
        status,
        "investigating" | "identified" | "monitoring" | "update" | "resolved"
    ) {
        return Err(validation(
            "Status must be one of investigating, identified, monitoring, update, resolved.",
        ));
    }
    let message = input.message.trim();
    check_message(message)?;
    let at = now();
    if status == "resolved" && incident.resolved_at.is_none() {
        if !incident.is_manual() {
            return Err(validation(
                "Auto-detected incidents resolve when the monitor recovers.",
            ));
        }
        check_incidents::resolve(&tx, id, &at)?;
    }
    let update = incident_updates::insert(&tx, id, user.id, (status, message), &at)?;
    commit(&app, tx, org)?;
    Ok((StatusCode::CREATED, Json(update)))
}

fn remove_update(
    State(app): State<Arc<App>>,
    Path((org, incident, id)): Path<(i64, i64, i64)>,
) -> Result<Json<Value>> {
    let mut db = app.db()?;
    let tx = db.transaction()?;
    find(&tx, org, incident)?;
    if !incident_updates::delete(&tx, incident, id)? {
        return Err(err(404, "Incident update not found"));
    }
    commit(&app, tx, org)?;
    Ok(Json(json!({"deleted": true})))
}
