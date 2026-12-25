//! Monitors as the dashboard edits them.

use std::sync::Arc;

use axum::{
    Json, Router,
    extract::{Path, State},
    http::StatusCode,
    routing::{get, post},
};
use chrono::Utc;
use rusqlite::{OptionalExtension, params};
use serde::{Deserialize, Serialize};
use serde_json::{Value, json};

use super::runners;
use crate::{
    Connection, Row,
    app::App,
    error::{Result, err, validation},
    ext,
    middleware::{
        auth::Identity,
        endpoint::{Role, allow},
        extract::Body,
    },
    models::project::Project,
    time::{display_date, now},
};
use crate::{
    db::dialect::EDIT_LOCK,
    models::name::Name,
    oncall,
    synthetics::{
        probe::{Kind, Probe},
        queue,
    },
};

/// How many incidents the page of a monitor shows.
const RECENT_INCIDENTS: usize = 20;

pub fn routes() -> Router<Arc<App>> {
    use Role::{Project, ProjectWriter};
    Router::new()
        .route(
            "/api/synthetics/checks",
            get(allow(Project, list).agents_read())
                .post(allow(ProjectWriter, create).agents_write()),
        )
        .route(
            "/api/synthetics/checks/{id}",
            get(allow(Project, show).agents_read())
                .put(allow(ProjectWriter, update).agents_write())
                .delete(allow(ProjectWriter, delete).agents_write()),
        )
        .route(
            "/api/synthetics/checks/{id}/run",
            post(allow(ProjectWriter, run).agents_write()),
        )
        .route(
            "/api/synthetics/open-count",
            get(allow(Project, down_count).agents_read()),
        )
}

#[derive(Serialize)]
#[serde(rename_all = "camelCase")]
pub struct Check {
    pub id: i64,
    pub project_id: String,
    pub name: String,
    pub check_type: Kind,
    pub enabled: bool,
    pub interval_seconds: i64,
    pub timeout_seconds: i64,
    pub config: Value,
    pub failure_threshold: i64,
    /// `up`, `down` or `unknown`.
    pub current_status: String,
    pub consecutive_failures: i64,
    last_run_at: Option<String>,
    last_state_change_at: Option<String>,
    next_run_at: Option<String>,
    created_at: String,
    updated_at: String,
}

impl Check {
    pub fn read(row: &Row) -> rusqlite::Result<Self> {
        let time = |column: &str| {
            row.get::<_, Option<String>>(column)
                .map(|time| time.map(display_date))
        };
        let kind: String = row.get("check_type")?;
        Ok(Self {
            id: row.get("id")?,
            project_id: row.get("project_id")?,
            name: row.get("name")?,
            check_type: Kind::parse(&kind).ok_or(rusqlite::Error::InvalidQuery)?,
            enabled: row.get("enabled")?,
            interval_seconds: row.get("interval_seconds")?,
            timeout_seconds: row.get("timeout_seconds")?,
            config: row.get("config")?,
            failure_threshold: row.get("failure_threshold")?,
            current_status: row.get("current_status")?,
            consecutive_failures: row.get("consecutive_failures")?,
            last_run_at: time("last_run_at")?,
            last_state_change_at: time("last_state_change_at")?,
            next_run_at: time("next_run_at")?,
            created_at: display_date(row.get("created_at")?),
            updated_at: display_date(row.get("updated_at")?),
        })
    }

    pub fn find(db: &Connection, project: &str, id: i64) -> Result<Self> {
        Self::select(db, project, id, "")
    }

    /// Reads a monitor to change it. It is locked before its runs and pages everywhere, so that two
    /// transactions never wait for each other.
    pub fn lock(tx: &Connection, project: &str, id: i64) -> Result<Self> {
        Self::select(tx, project, id, EDIT_LOCK)
    }

    fn select(db: &Connection, project: &str, id: i64, lock: &str) -> Result<Self> {
        db.query_row(
            &format!("SELECT * FROM synthetic_checks WHERE project_id=? AND id=?{lock}"),
            params![project, id],
            Self::read,
        )
        .optional()?
        .ok_or_else(|| err(404, "Check not found"))
    }

    pub fn all(db: &Connection, project: &str) -> Result<Vec<Self>> {
        Ok(db
            .prepare("SELECT * FROM synthetic_checks WHERE project_id=? ORDER BY name,id")?
            .query_map([project], Self::read)?
            .collect::<rusqlite::Result<_>>()?)
    }

    /// What tells the pages of one monitor from those of another.
    pub fn token(id: i64) -> String {
        format!("check:{id}")
    }
}

fn list(State(app): State<Arc<App>>, project: Project) -> Result<Json<Value>> {
    let checks = Check::all(&*app.read()?, &project.id)?;
    Ok(Json(json!({"checks": checks})))
}

#[derive(Serialize)]
#[serde(rename_all = "camelCase")]
struct Incident {
    id: i64,
    check_id: i64,
    project_id: Option<String>,
    status_page_id: Option<i64>,
    title: String,
    started_at: String,
    resolved_at: Option<String>,
    error_message: String,
    updates_count: i64,
    post_mortem_id: Option<i64>,
}

fn show(State(app): State<Arc<App>>, project: Project, Path(id): Path<i64>) -> Result<Json<Value>> {
    let db = app.read()?;
    let check = Check::find(&db, &project.id, id)?;
    let incidents = db
        .prepare(&format!(
            "SELECT i.*,(SELECT p.id FROM post_mortems p WHERE p.incident_id=i.id) AS post_mortem_id,
                (SELECT count(*) FROM incident_updates u WHERE u.incident_id=i.id) AS updates_count
            FROM check_incidents i WHERE check_id=? ORDER BY started_at DESC,id DESC LIMIT {RECENT_INCIDENTS}"
        ))?
        .query_map([id], |row| {
            Ok(Incident {
                id: row.get("id")?,
                check_id: id,
                project_id: row.get("project_id")?,
                status_page_id: row.get("status_page_id")?,
                title: row.get("title")?,
                started_at: display_date(row.get("started_at")?),
                resolved_at: row
                    .get::<_, Option<String>>("resolved_at")?
                    .map(display_date),
                error_message: row.get("error_message")?,
                updates_count: row.get("updates_count")?,
                post_mortem_id: row.get("post_mortem_id")?,
            })
        })?
        .collect::<rusqlite::Result<Vec<_>>>()?;
    Ok(Json(json!({"check": check, "incidents": incidents})))
}

#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
struct Edit {
    #[serde(default)]
    name: Name,
    /// Fixed once the monitor exists.
    #[serde(default)]
    check_type: String,
    enabled: Option<bool>,
    #[serde(default)]
    interval_seconds: i64,
    #[serde(default)]
    timeout_seconds: i64,
    #[serde(default)]
    failure_threshold: i64,
    config: Option<Value>,
}

impl Edit {
    fn check(&self) -> Result<()> {
        if !(30..=86400).contains(&self.interval_seconds) {
            return Err(validation(
                "Interval must be between 30 seconds and 24 hours.",
            ));
        }
        if !(1..=120).contains(&self.timeout_seconds) {
            return Err(validation("Timeout must be between 1 and 120 seconds."));
        }
        if !(1..=10).contains(&self.failure_threshold) {
            return Err(validation("Failure threshold must be between 1 and 10."));
        }
        Ok(())
    }
}

/// A browser probe is code that runs on the operator's machines.
fn forbid_agent(user: &Identity) -> Result<()> {
    if user.kind == "session" {
        return Ok(());
    }
    Err(err(
        403,
        "Browser probes run Playwright code on a runner. A person must write the test by hand, test it manually and review it before saving the probe in the dashboard.",
    ))
}

fn check_host(probe: &Probe) -> Result<()> {
    match probe {
        Probe::Http(http) => match http.host() {
            Ok(_) => Ok(()),
            Err(reason) => Err(validation(reason)),
        },
        _ => Ok(()),
    }
}

fn create(
    State(app): State<Arc<App>>,
    project: Project,
    user: Identity,
    Body(input): Body<Edit>,
) -> Result<(StatusCode, Json<Check>)> {
    let kind = Kind::parse(&input.check_type);
    if kind == Some(Kind::Browser) {
        forbid_agent(&user)?;
    }
    input.name.check()?;
    let kind = kind.ok_or_else(|| validation("Check type must be one of: http, tcp, browser."))?;
    input.check()?;
    let config = input
        .config
        .ok_or_else(|| validation("Check configuration is required."))?;
    let probe = Probe::read(kind, &config)?;
    check_host(&probe)?;
    probe.validate()?;
    if kind == Kind::Browser {
        runners::require_browser()?;
    }
    let mut db = app.db()?;
    let tx = db.transaction()?;
    ext::limit_check(&tx, project.org)?;
    let id = tx.query_row(
        "INSERT INTO synthetic_checks(project_id,name,check_type,enabled,interval_seconds,timeout_seconds,
            config,failure_threshold,next_run_at,created_at,updated_at)
        VALUES(?,?,?,?,?,?,?,?,?,?9,?9) RETURNING id",
        params![
            project.id,
            input.name.as_str(),
            kind.as_str(),
            input.enabled.unwrap_or(true),
            input.interval_seconds,
            input.timeout_seconds,
            config,
            input.failure_threshold,
            now()
        ],
        |row| row.get(0),
    )?;
    let check = Check::find(&tx, &project.id, id)?;
    tx.commit()?;
    Ok((StatusCode::CREATED, Json(check)))
}

fn update(
    State(app): State<Arc<App>>,
    project: Project,
    user: Identity,
    Path(id): Path<i64>,
    Body(input): Body<Edit>,
) -> Result<Json<Check>> {
    let old = Check::find(&*app.read()?, &project.id, id)?;
    if old.check_type == Kind::Browser && input.config.is_some() {
        forbid_agent(&user)?;
    }
    input.name.check()?;
    input.check()?;
    let enabled = input.enabled.unwrap_or(old.enabled);
    let config = input.config.unwrap_or_else(|| old.config.clone());
    let probe = Probe::read(old.check_type, &config)?;
    // A probe saved before Host was checked can be edited and paused, but not started again.
    let resumed = enabled && !old.enabled;
    let same = Probe::read(old.check_type, &old.config).is_ok_and(|old| old == probe);
    if resumed || !same {
        check_host(&probe)?;
    }
    probe.validate()?;

    let mut db = app.db()?;
    let tx = db.transaction()?;
    let old = Check::lock(&tx, &project.id, id)?;
    let at = now();
    tx.execute(
        "UPDATE synthetic_checks SET name=?,enabled=?,interval_seconds=?,timeout_seconds=?,config=?,
        failure_threshold=?,updated_at=?7,next_run_at=?7 WHERE id=?8",
        params![
            input.name.as_str(),
            enabled,
            input.interval_seconds,
            input.timeout_seconds,
            config,
            input.failure_threshold,
            at,
            id
        ],
    )?;
    if old.enabled && !enabled {
        queue::pause(&tx, id, Utc::now())?;
    }
    let check = Check::find(&tx, &project.id, id)?;
    tx.commit()?;
    Ok(Json(check))
}

fn delete(
    State(app): State<Arc<App>>,
    project: Project,
    Path(id): Path<i64>,
) -> Result<Json<Value>> {
    let mut db = app.db()?;
    let tx = db.transaction()?;
    Check::lock(&tx, &project.id, id)?;
    let rules = tx
        .prepare("SELECT id FROM notification_rules WHERE project_id=? AND rule_type='check_down'")?
        .query_map([&project.id], |row| row.get(0))?
        .collect::<rusqlite::Result<Vec<i64>>>()?;
    for rule in rules {
        oncall::recover(&tx, &project.id, rule, &Check::token(id))?;
    }
    tx.execute("DELETE FROM synthetic_checks WHERE id=?", [id])?;
    tx.commit()?;
    Ok(Json(json!({"deleted": true})))
}

fn run(State(app): State<Arc<App>>, project: Project, Path(id): Path<i64>) -> Result<Json<Value>> {
    let mut db = app.db()?;
    let tx = db.transaction()?;
    let check = Check::find(&tx, &project.id, id)?;
    if check.check_type == Kind::Browser {
        runners::require_browser()?;
    }
    if queue::waiting(&tx, id)? {
        return Err(validation("A run for this check is already queued."));
    }
    queue::enqueue(&tx, &check, Utc::now())?;
    tx.commit()?;
    Ok(Json(json!({"queued": true})))
}

fn down_count(State(app): State<Arc<App>>, project: Project) -> Result<Json<Value>> {
    let count: i64 = app.read()?.query_row(
        "SELECT count(*) FROM synthetic_checks
        WHERE project_id=? AND enabled=true AND current_status='down'",
        [&project.id],
        |row| row.get(0),
    )?;
    Ok(Json(json!({"count": count})))
}
