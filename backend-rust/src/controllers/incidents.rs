//! Incidents: outages that monitors found, and those that somebody recorded on a status page.

use std::sync::Arc;

use axum::{
    Json, Router,
    extract::{Path, State},
    http::StatusCode,
    routing::{delete, get, post, put},
};
use chrono::{DateTime, TimeDelta, Utc};
use rusqlite::{OptionalExtension, params};
use serde::{Deserialize, Serialize};
use serde_json::{Value, json};

use super::status_pages::StatusPage;
use crate::{
    Connection, Row,
    app::App,
    error::{Result, err, validation},
    middleware::{
        auth::Identity,
        endpoint::{Role, allow},
        extract::{Body, Query},
    },
    models::page::{Page, Paginated},
    time::{date, display_date, now, stamp},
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

/// One that a monitor found has a `check_id`, one that somebody recorded has a `status_page_id`.
#[derive(Serialize)]
#[serde(rename_all = "camelCase")]
pub struct Incident {
    pub id: i64,
    pub check_id: Option<i64>,
    project_id: Option<String>,
    status_page_id: Option<i64>,
    pub title: String,
    pub started_at: String,
    pub resolved_at: Option<String>,
    error_message: String,
}

const OF_ORGANIZATION: &str = "FROM check_incidents i
    LEFT JOIN synthetic_checks c ON c.id=i.check_id
    LEFT JOIN projects p ON p.id=c.project_id
    LEFT JOIN status_pages s ON s.id=i.status_page_id
    WHERE coalesce(s.organization_id,p.organization_id)=?1";

impl Incident {
    fn read(row: &Row) -> rusqlite::Result<Self> {
        Ok(Self {
            id: row.get("id")?,
            check_id: row.get("check_id")?,
            project_id: row.get("project_id")?,
            status_page_id: row.get("status_page_id")?,
            title: row.get("title")?,
            started_at: display_date(row.get("started_at")?),
            resolved_at: row
                .get::<_, Option<String>>("resolved_at")?
                .map(display_date),
            error_message: row.get("error_message")?,
        })
    }

    fn find(db: &Connection, org: i64, id: i64) -> Result<Self> {
        db.query_row(
            &format!("SELECT i.* {OF_ORGANIZATION} AND i.id=?2"),
            [org, id],
            Self::read,
        )
        .optional()?
        .ok_or_else(|| err(404, "Incident not found"))
    }

    /// Whether somebody recorded it.
    fn is_manual(&self) -> bool {
        self.status_page_id.is_some()
    }
}

/// An incident in a list.
#[derive(Serialize)]
#[serde(rename_all = "camelCase")]
pub struct Entry {
    #[serde(flatten)]
    pub incident: Incident,
    pub check_name: Option<String>,
    status_page_name: Option<String>,
    updates_count: i64,
    post_mortem_id: Option<i64>,
}

impl Entry {
    /// The incidents of an organization from the newest one, or those that were not over at `since`.
    pub fn all(db: &Connection, org: i64, since: Option<DateTime<Utc>>) -> Result<Vec<Self>> {
        let since = since.unwrap_or(DateTime::UNIX_EPOCH);
        Ok(db
            .prepare(&format!(
                "SELECT i.*,c.name AS check_name,s.name AS status_page_name,
                    (SELECT count(*) FROM incident_updates u WHERE u.incident_id=i.id) AS updates_count,
                    (SELECT m.id FROM post_mortems m WHERE m.incident_id=i.id) AS post_mortem_id
                {OF_ORGANIZATION} AND (i.started_at>=?2 OR i.resolved_at IS NULL OR i.resolved_at>=?2)
                ORDER BY i.started_at DESC,i.id DESC"
            ))?
            .query_map(params![org, stamp(since)], |row| {
                Ok(Self {
                    incident: Incident::read(row)?,
                    check_name: row.get("check_name")?,
                    status_page_name: row.get("status_page_name")?,
                    updates_count: row.get("updates_count")?,
                    post_mortem_id: row.get("post_mortem_id")?,
                })
            })?
            .collect::<rusqlite::Result<_>>()?)
    }

    /// Whether a status page shows it.
    pub fn is_on(&self, page: &StatusPage) -> bool {
        let of_check = |check| page.checks().any(|shown| shown == check);
        self.incident.status_page_id == Some(page.id)
            || self.incident.check_id.is_some_and(of_check)
    }

    fn matches(&self, search: &str) -> bool {
        let name = |name: &Option<String>| name.as_deref().unwrap_or_default().to_lowercase();
        let Incident {
            title,
            error_message,
            ..
        } = &self.incident;
        title.to_lowercase().contains(search)
            || error_message.to_lowercase().contains(search)
            || name(&self.check_name).contains(search)
            || name(&self.status_page_name).contains(search)
    }

    fn overlaps(&self, from: Option<DateTime<Utc>>, to: Option<DateTime<Utc>>) -> Result<bool> {
        let Incident {
            started_at,
            resolved_at,
            ..
        } = &self.incident;
        if let Some(to) = to
            && date(started_at)? > to
        {
            return Ok(false);
        }
        Ok(match (from, resolved_at) {
            (Some(from), Some(end)) => date(end)? >= from,
            _ => true,
        })
    }
}

fn paginate(entries: Vec<Entry>, page: Page) -> Paginated<Entry> {
    let pagination = page.of(entries.len());
    let shown = entries.into_iter().skip(page.offset()).take(page.size());
    Paginated {
        data: shown.collect(),
        pagination,
    }
}

fn recent(State(app): State<Arc<App>>, Path(org): Path<i64>) -> Result<Json<Value>> {
    let since = Utc::now() - TimeDelta::days(90);
    let incidents = Entry::all(&*app.read()?, org, Some(since))?;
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
    let page = StatusPage::find(&db, org, id)?;
    let mut entries = Entry::all(&db, org, None)?;
    entries.retain(|entry| entry.is_on(&page));
    Ok(Json(PageIncidents {
        incidents: paginate(entries, pagination),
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
    let search = input.search.to_lowercase();
    let mut entries = vec![];
    for entry in Entry::all(&*app.read()?, org, from)? {
        if entry.overlaps(from, to)? && entry.matches(&search) {
            entries.push(entry);
        }
    }
    Ok(Json(paginate(entries, page)))
}

/// What the public reads about the course of an incident.
#[derive(Serialize)]
#[serde(rename_all = "camelCase")]
pub struct Update {
    id: i64,
    incident_id: i64,
    pub status: String,
    pub message: String,
    created_by: Option<i64>,
    pub created_at: String,
}

impl Update {
    fn read(row: &Row) -> rusqlite::Result<Self> {
        Ok(Self {
            id: row.get("id")?,
            incident_id: row.get("incident_id")?,
            status: row.get("status")?,
            message: row.get("message")?,
            created_by: row.get("created_by")?,
            created_at: display_date(row.get("created_at")?),
        })
    }

    /// The updates of an incident from the newest one.
    pub fn of(db: &Connection, incident: i64) -> Result<Vec<Self>> {
        Ok(db
            .prepare(
                "SELECT * FROM incident_updates WHERE incident_id=? ORDER BY created_at DESC,id DESC",
            )?
            .query_map([incident], Self::read)?
            .collect::<rusqlite::Result<_>>()?)
    }

    fn insert(
        tx: &Connection,
        incident: i64,
        user: &Identity,
        (status, message): (&str, &str),
        at: &str,
    ) -> Result<Self> {
        Ok(tx.query_row(
            "INSERT INTO incident_updates(incident_id,status,message,created_by,created_at)
            VALUES(?,?,?,?,?) RETURNING *",
            params![incident, status, message, user.id, at],
            Self::read,
        )?)
    }
}

fn timeline(State(app): State<Arc<App>>, Path((org, id)): Path<(i64, i64)>) -> Result<Json<Value>> {
    let db = app.read()?;
    let incident = Incident::find(&db, org, id)?;
    let updates = Update::of(&db, id)?;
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
    StatusPage::find(&tx, org, page)?;
    let id = tx.query_row(
        "INSERT INTO check_incidents(status_page_id,title,started_at,resolved_at) VALUES(?,?,?,?)
        RETURNING id",
        params![page, title, stamp(start), end.map(stamp)],
        |row| row.get(0),
    )?;
    let (status, at) = match end {
        Some(end) => ("resolved", end),
        None => ("investigating", start),
    };
    Update::insert(&tx, id, &user, (status, message), &stamp(at))?;
    let incident = Incident::find(&tx, org, id)?;
    tx.commit()?;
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
    let old = Incident::find(&tx, org, id)?;
    if old.is_manual() && title.is_empty() {
        return Err(validation("Title is required."));
    }
    check_title(title)?;
    if !old.is_manual() && (input.started_at.is_some() || input.resolved_at.is_some()) {
        return Err(validation(
            "Start and resolve times of auto-detected incidents are managed by the monitor.",
        ));
    }
    tx.execute(
        "UPDATE check_incidents SET title=? WHERE id=?",
        params![title, id],
    )?;
    if old.is_manual() {
        let start = time(&input.started_at.unwrap_or_default(), "Started at")?;
        let start = start.map_or_else(|| date(&old.started_at), Ok)?;
        let end = match &input.resolved_at {
            Some(end) => time(end, "Resolved at")?,
            None => old.resolved_at.as_deref().map(date).transpose()?,
        };
        check_order(start, end)?;
        tx.execute(
            "UPDATE check_incidents SET started_at=?,resolved_at=? WHERE id=?",
            params![stamp(start), end.map(stamp), id],
        )?;
        let reopened = old.resolved_at.is_some() && end.is_none();
        if reopened {
            Update::insert(&tx, id, &user, ("investigating", ""), &now())?;
        }
    }
    let incident = Incident::find(&tx, org, id)?;
    tx.commit()?;
    Ok(Json(incident))
}

fn remove(State(app): State<Arc<App>>, Path((org, id)): Path<(i64, i64)>) -> Result<Json<Value>> {
    let mut db = app.db()?;
    let tx = db.transaction()?;
    if !Incident::find(&tx, org, id)?.is_manual() {
        return Err(validation(
            "Only manually recorded incidents can be deleted.",
        ));
    }
    tx.execute("DELETE FROM check_incidents WHERE id=?", [id])?;
    tx.commit()?;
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
) -> Result<(StatusCode, Json<Update>)> {
    let status = input.status.as_str();
    let mut db = app.db()?;
    let tx = db.transaction()?;
    let incident = Incident::find(&tx, org, id)?;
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
        tx.execute(
            "UPDATE check_incidents SET resolved_at=? WHERE id=?",
            params![at, id],
        )?;
    }
    let update = Update::insert(&tx, id, &user, (status, message), &at)?;
    tx.commit()?;
    Ok((StatusCode::CREATED, Json(update)))
}

fn remove_update(
    State(app): State<Arc<App>>,
    Path((org, incident, id)): Path<(i64, i64, i64)>,
) -> Result<Json<Value>> {
    let mut db = app.db()?;
    let tx = db.transaction()?;
    Incident::find(&tx, org, incident)?;
    let deleted = tx.execute(
        "DELETE FROM incident_updates WHERE id=? AND incident_id=?",
        [id, incident],
    )?;
    if deleted == 0 {
        return Err(err(404, "Incident update not found"));
    }
    tx.commit()?;
    Ok(Json(json!({"deleted": true})))
}
