//! Service level objectives: their API, and the error budgets a worker keeps up to date.

mod buckets;
pub(crate) mod compute;
mod count;
#[cfg(feature = "pgch")]
pub mod shards;
mod sli;

use std::sync::{
    Arc,
    atomic::{AtomicI64, Ordering},
};

use axum::{
    Json, Router,
    extract::{Path, State},
    http::StatusCode,
    routing::{get, post},
};
use chrono::{DateTime, Duration, Utc};
use rusqlite::{OptionalExtension, params};
use serde::{Deserialize, Serialize};
use serde_json::{Value, json};

pub use compute::start;

use crate::{
    Connection, Row,
    app::App,
    controllers::notification_rules::Rule,
    error::{Result, err, internal, validation},
    json::canonical,
    middleware::{
        auth::Identity,
        endpoint::{Role, allow},
        extract::Body,
    },
    models::project::Project,
    monitoring,
    time::{display_date, now},
    unwind::Lock,
};
use sli::{Definition, Sli};

/// The live replicas, as the shard leases count them: 1 until the first pass and on the embedded stores.
static INSTANCES: AtomicI64 = AtomicI64::new(1);

pub fn instances() -> i64 {
    INSTANCES.load(Ordering::Relaxed)
}

pub fn routes() -> Router<Arc<App>> {
    use Role::{Project, ProjectWriter};
    Router::new()
        .route(
            "/api/slos",
            get(allow(Project, list).agents_read())
                .post(allow(ProjectWriter, create).agents_write()),
        )
        .route(
            "/api/slos/{id}",
            get(allow(Project, detail).agents_read())
                .put(allow(ProjectWriter, update).agents_write())
                .delete(allow(ProjectWriter, delete).agents_write()),
        )
        .route(
            "/api/slos/{id}/series",
            post(allow(Project, series).agents_read()),
        )
        .route(
            "/api/slos/preview",
            post(allow(Project, preview).agents_read()),
        )
        .route(
            "/api/slos/breached-count",
            get(allow(Project, breached_count).agents_read()),
        )
}

#[derive(Debug, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct Slo {
    pub id: i64,
    project_id: String,
    pub name: String,
    description: String,
    sli_kind: String,
    sli_config: Value,
    target_percent: f64,
    pub window_days: i64,
    bucket_minutes: i64,
    pub enabled: bool,
    status: String,
    current_sli: Option<f64>,
    pub budget_remaining: Option<f64>,
    burn_rate_1h: Option<f64>,
    burn_rate_6h: Option<f64>,
    computed_at: Option<String>,
    history_from: Option<String>,
    pub last_bucket_at: Option<String>,
    sli_since: Option<String>,
    revision: i64,
    created_by: Option<i64>,
    created_at: Option<String>,
    updated_at: Option<String>,
}

impl Slo {
    fn read(row: &Row) -> rusqlite::Result<Self> {
        let time = |column: &str| {
            row.get::<_, Option<String>>(column)
                .map(|at| at.map(display_date))
        };
        Ok(Self {
            id: row.get("id")?,
            project_id: row.get("project_id")?,
            name: row.get("name")?,
            description: row.get("description")?,
            sli_kind: Sli::kind_of(row.get("sli_kind")?),
            sli_config: row.get("sli_config")?,
            target_percent: row.get("target_percent")?,
            window_days: row.get("window_days")?,
            bucket_minutes: row.get("bucket_minutes")?,
            enabled: row.get("enabled")?,
            status: row.get("status")?,
            current_sli: row.get("current_sli")?,
            budget_remaining: row.get("budget_remaining")?,
            burn_rate_1h: row.get("burn_rate_1h")?,
            burn_rate_6h: row.get("burn_rate_6h")?,
            computed_at: time("computed_at")?,
            history_from: time("history_from")?,
            last_bucket_at: time("last_bucket_at")?,
            sli_since: time("sli_since")?,
            revision: row.get("revision")?,
            created_by: row.get("created_by")?,
            created_at: time("created_at")?,
            updated_at: time("updated_at")?,
        })
    }

    fn find(db: &Connection, project: &str, id: i64) -> Result<Self> {
        db.query_row(
            "SELECT * FROM slos WHERE project_id=? AND id=?",
            params![project, id],
            Self::read,
        )
        .optional()?
        .ok_or_else(|| err(404, "SLO not found"))
    }

    fn sli(&self) -> Result<Sli> {
        Sli::read(&self.sli_kind, &self.sli_config)
    }

    /// How many times faster than allowed the last complete slices spent the error budget, and how
    /// many minutes they cover: `minutes`, in whole slices.
    pub fn burn_rate(&self, app: &App, minutes: i64) -> Result<(f64, i64)> {
        let slice = self.bucket_minutes;
        let minutes = (minutes + slice - 1) / slice * slice;
        let to = count::align(Utc::now().timestamp(), slice * 60);
        let from = to - minutes * 60;
        let key = (self.project_id.as_str(), self.id);
        let slices = buckets::read(app, key, (from, to), minutes * 60, None)?;
        let good = count::sum(&slices, from).ratio().unwrap_or(1.);
        Ok(((1. - good) / (1. - self.target_percent / 100.), minutes))
    }
}

/// The objective an alert rule watches, unless it is gone.
pub fn watched(app: &App, project: &str, id: i64) -> Result<Option<Slo>> {
    match Slo::find(&*app.read()?, project, id) {
        Err(error) if error.status() == 404 => Ok(None),
        found => found.map(Some),
    }
}

fn list(State(app): State<Arc<App>>, project: Project) -> Result<Json<Value>> {
    let slos = app
        .read()?
        .prepare("SELECT * FROM slos WHERE project_id=? ORDER BY name,id")?
        .query_map([&project.id], Slo::read)?
        .collect::<rusqlite::Result<Vec<_>>>()?;
    Ok(Json(json!({"slos": slos})))
}

/// An objective and the alert rules that watch it.
fn detail(
    State(app): State<Arc<App>>,
    project: Project,
    Path(id): Path<i64>,
) -> Result<Json<Value>> {
    let db = app.read()?;
    let slo = Slo::find(&db, &project.id, id)?;
    let rules = Rule::watching(&db, &project.id, id)?;
    Ok(Json(json!({"slo": slo, "rules": rules})))
}

fn breached_count(State(app): State<Arc<App>>, project: Project) -> Result<Json<Value>> {
    let count: i64 = app.read()?.query_row(
        "SELECT COUNT(*) FROM slos WHERE project_id=? AND enabled=true AND status='breached'",
        [&project.id],
        |row| row.get(0),
    )?;
    Ok(Json(json!({"count": count})))
}

#[derive(Default, Deserialize)]
#[serde(default, rename_all = "camelCase")]
struct Request {
    name: String,
    description: String,
    #[serde(flatten)]
    definition: Definition,
    target_percent: f64,
    window_days: i64,
    enabled: Option<bool>,
}

/// What of a request is stored.
struct Checked<'a> {
    name: &'a str,
    description: &'a str,
    sli: Sli,
    bucket_minutes: i64,
}

impl Request {
    fn checked(&self, db: &Connection, project: &Project) -> Result<Checked<'_>> {
        let name = self.name.trim();
        let description = self.description.trim();
        if name.is_empty() {
            return Err(validation("Name is required."));
        }
        if name.len() > 200 {
            return Err(validation("Name must be 200 characters or fewer."));
        }
        if description.len() > 2000 {
            return Err(validation("Description must be 2000 characters or fewer."));
        }
        if !(self.target_percent > 0. && self.target_percent < 100.) {
            return Err(validation("Target must be above 0 and below 100 percent."));
        }
        if !matches!(self.window_days, 7 | 30 | 90) {
            return Err(validation("Window must be 7, 30 or 90 days."));
        }
        let (sli, bucket_minutes) = self.definition.checked()?;
        if let Sli::Monitor(monitor) = &sli {
            let mut exists =
                db.prepare("SELECT 1 FROM synthetic_checks WHERE project_id=? AND id=?")?;
            for check in &monitor.check_ids {
                if !exists.exists(params![project.id, check])? {
                    let missing = format!("Monitor {check} was not found in this project.");
                    return Err(validation(&missing));
                }
            }
        }
        Ok(Checked {
            name,
            description,
            sli,
            bucket_minutes,
        })
    }
}

fn create(
    State(app): State<Arc<App>>,
    project: Project,
    user: Identity,
    Body(request): Body<Request>,
) -> Result<(StatusCode, Json<Slo>)> {
    let mut db = app.db()?;
    let tx = db.transaction()?;
    let checked = request.checked(&tx, &project)?;
    let at = now();
    let id = tx.query_row(
        "INSERT INTO slos(project_id,name,description,sli_kind,sli_config,target_percent,window_days,
            bucket_minutes,enabled,created_by,sli_since,created_at,updated_at)
        VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?) RETURNING id",
        params![
            project.id,
            checked.name,
            checked.description,
            checked.sli.stored_kind(),
            canonical(&checked.sli).map_err(internal)?,
            request.target_percent,
            request.window_days,
            checked.bucket_minutes,
            request.enabled.unwrap_or(true),
            user.id,
            at,
            at,
            at
        ],
        |row| row.get(0),
    )?;
    let created = Slo::find(&tx, &project.id, id)?;
    tx.commit()?;
    drop(db);
    wake(&app);
    Ok((StatusCode::CREATED, Json(created)))
}

fn update(
    State(app): State<Arc<App>>,
    project: Project,
    Path(id): Path<i64>,
    Body(request): Body<Request>,
) -> Result<Json<Slo>> {
    let _publishing = app.slo_publish.guard();
    let mut db = app.db()?;
    let tx = db.transaction()?;
    let old = Slo::find(&tx, &project.id, id)?;
    let checked = request.checked(&tx, &project)?;
    let same_indicator = old.bucket_minutes == checked.bucket_minutes
        && old
            .sli()
            .and_then(Sli::checked)
            .is_ok_and(|old| old == checked.sli);
    let at = now();
    tx.execute(
        "UPDATE slos SET name=?,description=?,sli_kind=?,sli_config=?,target_percent=?,window_days=?,
            bucket_minutes=?,enabled=?,updated_at=?,revision=revision+1
        WHERE project_id=? AND id=?",
        params![
            checked.name,
            checked.description,
            checked.sli.stored_kind(),
            canonical(&checked.sli).map_err(internal)?,
            request.target_percent,
            request.window_days,
            checked.bucket_minutes,
            request.enabled.unwrap_or(old.enabled),
            at,
            project.id,
            id
        ],
    )?;
    if !same_indicator {
        tx.execute(
            "UPDATE slos SET status='no_data',current_sli=NULL,budget_remaining=NULL,burn_rate_1h=NULL,
                burn_rate_6h=NULL,computed_at=NULL,history_from=NULL,last_bucket_at=NULL,gap_from=NULL,
                gap_to=NULL,sli_since=? WHERE id=?",
            params![at, id],
        )?;
    }
    let updated = Slo::find(&tx, &project.id, id)?;
    tx.commit()?;
    drop(db);
    wake(&app);
    Ok(Json(updated))
}

fn delete(
    State(app): State<Arc<App>>,
    project: Project,
    Path(id): Path<i64>,
) -> Result<Json<Value>> {
    let _publishing = app.slo_publish.guard();
    let mut db = app.db()?;
    let tx = db.transaction()?;
    Slo::find(&tx, &project.id, id)?;
    for rule in Rule::watching(&tx, &project.id, id)? {
        rule.remove_with_pages(&tx)?;
    }
    tx.execute(
        "DELETE FROM slos WHERE project_id=? AND id=?",
        params![project.id, id],
    )?;
    tx.commit()?;
    drop(db);
    if let Err(error) = buckets::clear(&app, &project.id, id) {
        monitoring::capture_error("failed to delete buckets of a deleted SLO", &error);
    }
    Ok(Json(json!({"deleted": true})))
}

/// The worker computes what changed without waiting for its next tick.
fn wake(app: &App) {
    // A full channel means that it is about to run anyway.
    let _ = app.slo_wake.try_send(());
}

fn preview(
    State(app): State<Arc<App>>,
    project: Project,
    Body(definition): Body<Definition>,
) -> Result<Json<Value>> {
    let (sli, minutes) = definition.checked()?;
    let step = minutes * 60;
    let to = count::align(Utc::now().timestamp(), step);
    let from = to - compute::DAY;
    let slices = count::Window {
        project: &project.id,
        sli: &sli,
        step,
        from,
        to,
        since: to,
        until: None,
    }
    .count(&app)
    .map_err(|error| match error.status() {
        503 | 504 => err(504, "SLO preview timed out."),
        _ => error,
    })?;
    let sum = count::sum(&slices, from);
    Ok(Json(json!({
        "from": count::instant(from),
        "to": count::instant(to),
        "good": sum.good,
        "total": sum.total,
        "sli": sum.ratio().map(|ratio| 100. * ratio),
    })))
}

#[derive(Default, Deserialize)]
#[serde(default, rename_all = "camelCase")]
struct SeriesRequest {
    from_date: Option<DateTime<Utc>>,
    to_date: Option<DateTime<Utc>>,
    interval_minutes: i64,
}

const LONGEST_SERIES: i64 = 91 * compute::DAY;
const MOST_POINTS: i64 = 2000;

fn series(
    State(app): State<Arc<App>>,
    project: Project,
    Path(id): Path<i64>,
    Body(request): Body<SeriesRequest>,
) -> Result<Json<Value>> {
    let from = request
        .from_date
        .unwrap_or_else(|| Utc::now() - Duration::hours(24));
    let to = request.to_date.unwrap_or_else(Utc::now);
    if to <= from {
        return Err(validation("toDate must be after fromDate."));
    }
    let to = to.timestamp();
    let from = from.timestamp().max(to - LONGEST_SERIES);
    let asked = match request.interval_minutes {
        ..1 => 60,
        minutes => minutes.min(1440),
    };
    let step = 60 * asked.max(((to - from) as u64).div_ceil(60 * MOST_POINTS as u64) as i64);
    let points: Vec<_> = buckets::read(&app, (&project.id, id), (from, to), step, None)?
        .into_iter()
        .map(|(at, count)| {
            json!({"bucket": count::instant(at), "good": count.good, "total": count.total})
        })
        .collect();
    Ok(Json(json!({"buckets": points})))
}
