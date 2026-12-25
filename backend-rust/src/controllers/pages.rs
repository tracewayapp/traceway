//! Pages: the alerts that wait for a person, and who took them.

use std::{
    collections::{BTreeMap, BTreeSet},
    sync::Arc,
};

use axum::{
    Json, Router,
    extract::{Path, State},
    http::StatusCode,
    routing::{get, post},
};
use rusqlite::{OptionalExtension, params};
use serde::{Deserialize, Serialize};
use serde_json::{Value, json};

use crate::{
    Connection, Row,
    app::App,
    controllers::account::Project,
    db::telemetry,
    error::{Error, Result, err, validation},
    middleware::{
        auth::Identity,
        endpoint::{Role, allow},
        extract::{self, Body, Raw},
    },
    notifications::delivery,
    time::{display_date, now},
};

const MAX_BULK: usize = 100;
/// The kinds of rules whose dedup key ends in the hash of an issue.
const ABOUT_ISSUES: [&str; 3] = ["new_error", "error_regression", "error_impact"];

pub fn routes() -> Router<Arc<App>> {
    use Role::Project;
    Router::new()
        .route(
            "/api/pages/open-count",
            get(allow(Project, open_count).agents_read()),
        )
        .route(
            "/api/pages/for-issues",
            post(allow(Project, for_issues).agents_read()),
        )
        .route(
            "/api/pages/bulk-acknowledge",
            post(allow(Project, bulk_acknowledge)),
        )
        .route(
            "/api/pages/bulk-resolve",
            post(allow(Project, bulk_resolve)),
        )
        .route("/api/pages/{id}", get(allow(Project, show).agents_read()))
        .route(
            "/api/pages/{id}/acknowledge",
            post(allow(Project, acknowledge).agents_write()),
        )
        .route(
            "/api/pages/{id}/resolve",
            post(allow(Project, resolve_page).agents_write()),
        )
}

#[derive(Default, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct Page {
    pub id: i64,
    pub organization_id: i64,
    pub project_id: String,
    policy_id: Option<i64>,
    pub policy_snapshot: Value,
    rule_id: Option<i64>,
    pub rule_name: String,
    pub rule_type: String,
    pub subject: String,
    pub body: String,
    pub url: String,
    pub severity: String,
    pub urgency: String,
    pub status: String,
    pub event_count: i64,
    pub last_event_at: Option<String>,
    /// The step that was notified last, from 0. It is -1 before the first one.
    pub escalation_level: i64,
    pub repeat_iteration: i64,
    next_escalation_at: Option<String>,
    last_escalated_at: Option<String>,
    pub acknowledged_by: Option<i64>,
    acknowledged_via: String,
    pub acknowledged_at: Option<String>,
    resolved_by: Option<i64>,
    resolved_at: Option<String>,
    pub created_at: Option<String>,
    updated_at: Option<String>,
    issue_hash: String,
    #[serde(skip_serializing_if = "Option::is_none")]
    acknowledged_by_name: Option<String>,
    #[serde(skip_serializing_if = "Option::is_none")]
    resolved_by_name: Option<String>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub project_name: Option<String>,
}

impl Page {
    pub fn read(row: &Row) -> rusqlite::Result<Self> {
        let time = |column: &str| {
            row.get::<_, Option<String>>(column)
                .map(|time| time.map(display_date))
        };
        let rule_type: String = row.get("rule_type")?;
        let key: String = row.get("dedup_key")?;
        let issue_hash = key
            .split_once('|')
            .filter(|_| ABOUT_ISSUES.contains(&rule_type.as_str()))
            .map(|(_, hash)| hash.to_owned());
        Ok(Self {
            id: row.get("id")?,
            organization_id: row.get("organization_id")?,
            project_id: row.get("project_id")?,
            policy_id: row.get("policy_id")?,
            policy_snapshot: row.get("policy_snapshot")?,
            rule_id: row.get("rule_id")?,
            rule_name: row.get("rule_name")?,
            rule_type,
            subject: row.get("subject")?,
            body: row.get("body")?,
            url: row.get("url")?,
            severity: row.get("severity")?,
            urgency: row.get("urgency")?,
            status: row.get("status")?,
            event_count: row.get("event_count")?,
            last_event_at: time("last_event_at")?,
            escalation_level: row.get("escalation_level")?,
            repeat_iteration: row.get("repeat_iteration")?,
            next_escalation_at: time("next_escalation_at")?,
            last_escalated_at: time("last_escalated_at")?,
            acknowledged_by: row.get("acknowledged_by")?,
            acknowledged_via: row.get("acknowledged_via")?,
            acknowledged_at: time("acknowledged_at")?,
            resolved_by: row.get("resolved_by")?,
            resolved_at: time("resolved_at")?,
            created_at: time("created_at")?,
            updated_at: time("updated_at")?,
            issue_hash: issue_hash.unwrap_or_default(),
            ..Self::default()
        })
    }

    fn find(db: &Connection, project: &str, id: i64) -> Result<Option<Self>> {
        Ok(db
            .query_row(
                "SELECT * FROM pages WHERE id=? AND project_id=?",
                params![id, project],
                Self::read,
            )
            .optional()?)
    }

    /// With the names of the people who acknowledged and resolved it.
    pub fn named(mut self, users: &Users) -> Self {
        let name = |user: Option<i64>| {
            let name = users.get(&user?).filter(|name| !name.is_empty());
            name.cloned()
        };
        self.acknowledged_by_name = name(self.acknowledged_by);
        self.resolved_by_name = name(self.resolved_by);
        self
    }
}

type Users = BTreeMap<i64, String>;

pub fn users(db: &Connection, org: i64) -> Result<Users> {
    Ok(db
        .prepare(
            "SELECT u.id,u.name FROM users u JOIN organization_users m ON m.user_id=u.id
            WHERE m.organization_id=?",
        )?
        .query_map([org], |row| Ok((row.get(0)?, row.get(1)?)))?
        .collect::<rusqlite::Result<_>>()?)
}

/// Returns whether the page was open.
pub fn acknowledged(db: &Connection, id: i64, user: Option<i64>, via: &str) -> Result<bool> {
    let changed = db.execute(
        "UPDATE pages SET status='acknowledged',acknowledged_by=?,acknowledged_at=?2,next_escalation_at=NULL,
        updated_at=?2,acknowledged_via=?3 WHERE id=?4 AND status='open'",
        params![user, now(), via, id],
    )?;
    if changed == 1 {
        delivery::cancel_page(db, id)?;
    }
    Ok(changed == 1)
}

/// Returns whether the page was unresolved.
fn resolved(db: &Connection, id: i64, user: Option<i64>) -> Result<bool> {
    let changed = db.execute(
        "UPDATE pages SET status='resolved',resolved_by=?,resolved_at=?2,next_escalation_at=NULL,updated_at=?2
        WHERE id=?3 AND status<>'resolved'",
        params![user, now(), id],
    )?;
    if changed == 1 {
        delivery::cancel_page(db, id)?;
    }
    Ok(changed == 1)
}

/// Resolves a page whose reason is gone, with what is still queued for it.
pub fn resolve(db: &Connection, id: i64) -> Result<bool> {
    resolved(db, id, None)
}

fn open_count(State(app): State<Arc<App>>, project: Project) -> Result<Json<Value>> {
    let count: i64 = app.read()?.query_row(
        "SELECT count(*) FROM pages WHERE project_id=? AND status='open'",
        [&project.id],
        |row| row.get(0),
    )?;
    Ok(Json(json!({"count": count})))
}

#[derive(Deserialize)]
struct Issues {
    hashes: Vec<String>,
}

fn for_issues(
    State(app): State<Arc<App>>,
    project: Project,
    Body(input): Body<Issues>,
) -> Result<Json<Value>> {
    if input.hashes.len() > MAX_BULK {
        return Err(validation("a maximum of 100 issues can be checked at once"));
    }
    let kinds = ABOUT_ISSUES.map(|kind| format!("'{kind}'")).join(",");
    let db = app.read()?;
    let mut count = db.prepare(&format!(
        "SELECT count(*) FROM pages WHERE project_id=? AND status<>'resolved' AND rule_type IN ({kinds})
        AND dedup_key LIKE ? ESCAPE '\\'"
    ))?;
    let mut pages = 0;
    for hash in BTreeSet::from_iter(&input.hashes) {
        let pattern = telemetry::like_pattern(&format!("|{hash}"));
        let pattern = pattern.strip_suffix('%').unwrap_or(&pattern);
        pages += count.query_row(params![project.id, pattern], |row| row.get::<_, i64>(0))?;
    }
    Ok(Json(json!({"count": pages})))
}

#[derive(Serialize)]
#[serde(rename_all = "camelCase")]
struct Notification {
    id: i64,
    page_id: i64,
    level: i64,
    iteration: i64,
    user_id: Option<i64>,
    target_desc: String,
    method_type: String,
    status: String,
    error_msg: String,
    scheduled_for: Option<String>,
    created_at: String,
    sent_at: Option<String>,
}

fn show(State(app): State<Arc<App>>, project: Project, Path(id): Path<i64>) -> Result<Json<Value>> {
    let db = app.read()?;
    let page = Page::find(&db, &project.id, id)?.ok_or_else(missing)?;
    let users = users(&db, project.org)?;
    let time = |time: Option<String>| time.map(display_date);
    let notifications = db
        .prepare("SELECT * FROM page_notifications WHERE page_id=? ORDER BY id")?
        .query_map([id], |row| {
            Ok(Notification {
                id: row.get("id")?,
                page_id: row.get("page_id")?,
                level: row.get("level")?,
                iteration: row.get("iteration")?,
                user_id: row.get("user_id")?,
                target_desc: row.get("target_desc")?,
                method_type: row.get("method_type")?,
                status: row.get("status")?,
                error_msg: row.get("error_msg")?,
                scheduled_for: time(row.get("scheduled_for")?),
                created_at: display_date(row.get("created_at")?),
                sent_at: time(row.get("sent_at")?),
            })
        })?
        .collect::<rusqlite::Result<Vec<_>>>()?;
    Ok(Json(json!({
        "page": page.named(&users),
        "notifications": notifications,
        "users": users,
    })))
}

pub fn missing() -> Error {
    err(404, "Page not found")
}

fn conflict(message: &str, status: &str) -> Error {
    let body = json!({"error": message, "status": status});
    Error::json(StatusCode::CONFLICT, body)
}

fn acknowledge(
    State(app): State<Arc<App>>,
    project: Project,
    user: Identity,
    Path(id): Path<i64>,
) -> Result<Json<Value>> {
    let mut db = app.db()?;
    let tx = db.transaction()?;
    let page = Page::find(&tx, &project.id, id)?.ok_or_else(missing)?;
    if !acknowledged(&tx, id, Some(user.id), "dashboard")? {
        return Err(conflict("Page is not open", &page.status));
    }
    tx.commit()?;
    Ok(Json(json!({"message": "Page acknowledged"})))
}

#[derive(Default, Deserialize)]
#[serde(default, rename_all = "camelCase")]
struct Resolve {
    archive_issue: bool,
}

/// The body is optional.
fn resolve_page(
    State(app): State<Arc<App>>,
    project: Project,
    user: Identity,
    Path(id): Path<i64>,
    Raw(body): Raw,
) -> Result<Json<Value>> {
    let input: Resolve = if body.trim_ascii().is_empty() {
        Resolve::default()
    } else {
        extract::json(&body)?
    };
    let mut db = app.db()?;
    let tx = db.transaction()?;
    let page = Page::find(&tx, &project.id, id)?.ok_or_else(missing)?;
    if !resolved(&tx, id, Some(user.id))? {
        return Err(conflict("Page is already resolved", "resolved"));
    }
    if input.archive_issue {
        if page.issue_hash.is_empty() {
            return Err(validation("This page is not linked to an issue"));
        }
        if project.readonly {
            return Err(err(
                403,
                "Your role in this project is read-only, so archiving the issue is not permitted.",
            ));
        }
        archive(&app, &project.id, &BTreeSet::from([page.issue_hash]))?;
    }
    tx.commit()?;
    Ok(Json(
        json!({"message": "Page resolved", "archivedIssue": input.archive_issue}),
    ))
}

#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
struct Bulk {
    ids: Vec<i64>,
    #[serde(default)]
    archive_issues: bool,
}

impl Bulk {
    fn check(&self, done: &str) -> Result<()> {
        if self.ids.is_empty() {
            return Err(err(400, "ids array is required"));
        }
        if self.ids.len() > MAX_BULK {
            return Err(validation(&format!(
                "a maximum of 100 pages can be {done} at once"
            )));
        }
        Ok(())
    }
}

fn bulk_acknowledge(
    State(app): State<Arc<App>>,
    project: Project,
    user: Identity,
    Body(input): Body<Bulk>,
) -> Result<Json<Value>> {
    input.check("acknowledged")?;
    let mut db = app.db()?;
    let tx = db.transaction()?;
    let mut count = 0;
    for id in input.ids {
        let found = Page::find(&tx, &project.id, id)?.is_some();
        count += usize::from(found && acknowledged(&tx, id, Some(user.id), "dashboard")?);
    }
    tx.commit()?;
    Ok(Json(json!({"acknowledged": count})))
}

fn bulk_resolve(
    State(app): State<Arc<App>>,
    project: Project,
    user: Identity,
    Body(input): Body<Bulk>,
) -> Result<Json<Value>> {
    input.check("resolved")?;
    let mut db = app.db()?;
    let tx = db.transaction()?;
    let mut count = 0;
    let mut issues = BTreeSet::new();
    for id in input.ids {
        let Some(page) = Page::find(&tx, &project.id, id)? else {
            continue;
        };
        // The issue of a page that somebody else resolved first is archived all the same.
        if input.archive_issues && !page.issue_hash.is_empty() {
            issues.insert(page.issue_hash);
        }
        count += usize::from(resolved(&tx, id, Some(user.id))?);
    }
    if !issues.is_empty() {
        if project.readonly {
            return Err(err(
                403,
                "Your role in this project is read-only, so archiving the issues is not permitted.",
            ));
        }
        archive(&app, &project.id, &issues)?;
    }
    tx.commit()?;
    Ok(Json(
        json!({"resolved": count, "archivedIssues": issues.len()}),
    ))
}

fn archive(app: &App, project: &str, issues: &BTreeSet<String>) -> Result<()> {
    let mut store = app.store()?;
    let tx = store.transaction()?;
    let at = now();
    for hash in issues {
        tx.prepare_cached(
            "INSERT OR REPLACE INTO archived_exceptions(project_id,exception_hash,archived_at) VALUES(?,?,?)",
        )?
        .execute(telemetry::params![project, hash, at])?;
    }
    tx.commit()?;
    Ok(())
}
