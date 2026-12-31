//! Monitors as the dashboard edits them.

use std::sync::Arc;

use axum::{
    Json, Router,
    extract::{Path, State},
    http::StatusCode,
    routing::{get, post},
};
use chrono::Utc;
use serde::Deserialize;
use serde_json::{Value, json};

use crate::{
    Connection,
    app::App,
    error::{Result, err, validation},
    ext,
    middleware::{
        auth::Identity,
        endpoint::{Role, allow},
        extract::Body,
    },
    models::{
        name::Name,
        project::Project,
        synthetic_check::{Check, Kind},
    },
    oncall,
    repositories::transactional::{
        check_incidents, check_runs, notification_rules, organizations,
        synthetic_checks::{self, Settings},
    },
    synthetics::{browser, probe::Probe, queue},
    time::{now, stamp},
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

/// The monitor, or a 404.
fn found(check: Option<Check>) -> Result<Check> {
    check.ok_or_else(|| err(404, "Check not found"))
}

fn find(db: &Connection, project: &str, id: i64) -> Result<Check> {
    found(synthetic_checks::find(db, project, id)?)
}

fn lock(tx: &Connection, project: &str, id: i64) -> Result<Check> {
    found(synthetic_checks::lock(tx, project, id)?)
}

fn list(State(app): State<Arc<App>>, project: Project) -> Result<Json<Value>> {
    let checks = synthetic_checks::list(&*app.read()?, &project.id)?;
    Ok(Json(json!({"checks": checks})))
}

fn show(State(app): State<Arc<App>>, project: Project, Path(id): Path<i64>) -> Result<Json<Value>> {
    let db = app.read()?;
    let check = find(&db, &project.id, id)?;
    let incidents = check_incidents::of_check(&db, id, RECENT_INCIDENTS)?;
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
        browser::require_browser()?;
    }
    let mut db = app.db()?;
    let tx = db.transaction()?;
    organizations::lock(&tx, project.org)?;
    ext::limit_check(&tx, project.org)?;
    let settings = Settings {
        name: input.name.as_str(),
        enabled: input.enabled.unwrap_or(true),
        interval_seconds: input.interval_seconds,
        timeout_seconds: input.timeout_seconds,
        config: &config,
        failure_threshold: input.failure_threshold,
    };
    let id = synthetic_checks::insert(&tx, &project.id, kind, &settings, &now())?;
    let check = find(&tx, &project.id, id)?;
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
    let old = find(&*app.read()?, &project.id, id)?;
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
    let old = lock(&tx, &project.id, id)?;
    let settings = Settings {
        name: input.name.as_str(),
        enabled,
        interval_seconds: input.interval_seconds,
        timeout_seconds: input.timeout_seconds,
        config: &config,
        failure_threshold: input.failure_threshold,
    };
    synthetic_checks::update(&tx, id, &settings, &now())?;
    if old.enabled && !enabled {
        check_runs::pause(&tx, id, &stamp(Utc::now()))?;
    }
    let check = find(&tx, &project.id, id)?;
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
    found(synthetic_checks::lock_to_delete(&tx, &project.id, id)?)?;
    let rules = notification_rules::about_checks(&tx, &project.id)?;
    for rule in rules {
        oncall::recover(&tx, &project.id, rule, &Check::token(id))?;
    }
    synthetic_checks::delete(&tx, id)?;
    tx.commit()?;
    Ok(Json(json!({"deleted": true})))
}

fn run(State(app): State<Arc<App>>, project: Project, Path(id): Path<i64>) -> Result<Json<Value>> {
    let mut db = app.db()?;
    let tx = db.transaction()?;
    let check = lock(&tx, &project.id, id)?;
    if check.check_type == Kind::Browser {
        browser::require_browser()?;
    }
    if check_runs::waiting(&tx, id)? {
        return Err(validation("A run for this check is already queued."));
    }
    queue::enqueue(&tx, &check, Utc::now())?;
    tx.commit()?;
    queue::wake();
    Ok(Json(json!({"queued": true})))
}

fn down_count(State(app): State<Arc<App>>, project: Project) -> Result<Json<Value>> {
    let count = synthetic_checks::down(&*app.read()?, &project.id)?;
    Ok(Json(json!({"count": count})))
}
