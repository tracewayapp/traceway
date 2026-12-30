//! Service level objectives.

use std::sync::Arc;

use axum::{
    Json, Router,
    extract::{Path, State},
    http::StatusCode,
    routing::{get, post},
};
use chrono::{DateTime, Duration, Utc};
use serde::Deserialize;
use serde_json::{Value, json};

use crate::{
    Connection,
    app::App,
    error::{Result, err, internal, validation},
    json::canonical,
    middleware::{
        auth::Identity,
        endpoint::{Role, allow},
        extract::Body,
    },
    models::{
        project::Project,
        sli::Sli,
        slo::{Count, Settings, Slices, Slo, align, instant, sum},
    },
    monitoring,
    notifications::rules::edit,
    repositories::{
        telemetry::slo_buckets,
        transactional::{notification_rules, slos, synthetic_checks},
    },
    slo::{self, Definition, Window},
    time::now,
    unwind::Lock,
};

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

fn find(db: &Connection, project: &str, id: i64) -> Result<Slo> {
    slos::find(db, project, id)?.ok_or_else(|| err(404, "SLO not found"))
}

fn list(State(app): State<Arc<App>>, project: Project) -> Result<Json<Value>> {
    let slos = slos::list(&*app.read()?, &project.id)?;
    Ok(Json(json!({"slos": slos})))
}

/// An objective and the alert rules that watch it.
fn detail(
    State(app): State<Arc<App>>,
    project: Project,
    Path(id): Path<i64>,
) -> Result<Json<Value>> {
    let db = app.read()?;
    let slo = find(&db, &project.id, id)?;
    let rules = edit::watching(&db, &project.id, id)?;
    Ok(Json(json!({"slo": slo, "rules": rules})))
}

fn breached_count(State(app): State<Arc<App>>, project: Project) -> Result<Json<Value>> {
    let count = slos::breached(&*app.read()?, &project.id)?;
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
        if let Sli::Monitor(monitor) = &sli
            && let Some(check) = synthetic_checks::missing(db, &project.id, &monitor.check_ids)?
        {
            let missing = format!("Monitor {check} was not found in this project.");
            return Err(validation(&missing));
        }
        Ok(Checked {
            name,
            description,
            sli,
            bucket_minutes,
        })
    }
}

impl Checked<'_> {
    fn settings(&self, request: &Request, enabled: bool) -> Result<Settings<'_>> {
        Ok(Settings {
            name: self.name,
            description: self.description,
            sli_kind: self.sli.stored_kind(),
            sli_config: canonical(&self.sli).map_err(internal)?,
            target_percent: request.target_percent,
            window_days: request.window_days,
            bucket_minutes: self.bucket_minutes,
            enabled,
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
    let settings = checked.settings(&request, request.enabled.unwrap_or(true))?;
    let id = slos::insert(&tx, &project.id, &settings, user.id, &at)?;
    let created = find(&tx, &project.id, id)?;
    tx.commit()?;
    drop(db);
    slo::wake(&app);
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
    let old = find(&tx, &project.id, id)?;
    let checked = request.checked(&tx, &project)?;
    let same_indicator = old.bucket_minutes == checked.bucket_minutes
        && old
            .sli()
            .and_then(Sli::checked)
            .is_ok_and(|old| old == checked.sli);
    let at = now();
    let settings = checked.settings(&request, request.enabled.unwrap_or(old.enabled))?;
    slos::update(&tx, &project.id, id, &settings, &at)?;
    if !same_indicator {
        slos::reset(&tx, id, &at)?;
    }
    let updated = find(&tx, &project.id, id)?;
    tx.commit()?;
    drop(db);
    slo::wake(&app);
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
    find(&tx, &project.id, id)?;
    let rules = edit::watching(&tx, &project.id, id)?;
    for rule in &rules {
        notification_rules::lock(&tx, &project.id, rule.id)?;
        edit::remove(&tx, rule)?;
    }
    slos::delete(&tx, &project.id, id)?;
    tx.commit()?;
    drop(db);
    for rule in rules {
        app.rules.forget(rule.id);
    }
    let cleared = app
        .store()
        .and_then(|db| slo_buckets::clear(&db, &project.id, id));
    if let Err(error) = cleared {
        monitoring::capture_error("failed to delete buckets of a deleted SLO", &error);
    }
    Ok(Json(json!({"deleted": true})))
}

#[derive(Default, Deserialize)]
#[serde(default)]
struct PreviewRequest {
    #[serde(flatten)]
    definition: Definition,
    /// Also answer the counts of each hour that has any.
    hourly: bool,
}

fn preview(
    State(app): State<Arc<App>>,
    project: Project,
    Body(request): Body<PreviewRequest>,
) -> Result<Json<Value>> {
    let (sli, minutes) = request.definition.checked()?;
    let step = minutes * 60;
    let to = align(Utc::now().timestamp(), step);
    let from = to - slo::DAY;
    let slices = Window {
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
    let sum = sum(&slices, from);
    let mut answer = json!({
        "from": instant(from),
        "to": instant(to),
        "good": sum.good,
        "total": sum.total,
        "sli": sum.ratio().map(|ratio| 100. * ratio),
    });
    if request.hourly {
        answer["hourly"] = points(by_hour(&slices));
    }
    Ok(Json(answer))
}

#[derive(Default, Deserialize)]
#[serde(default, rename_all = "camelCase")]
struct SeriesRequest {
    from_date: Option<DateTime<Utc>>,
    to_date: Option<DateTime<Utc>>,
    interval_minutes: i64,
}

const LONGEST_SERIES: i64 = 91 * slo::DAY;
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
    let buckets = slo_buckets::read(&*app.view(None)?, (&project.id, id), (from, to), step)?;
    Ok(Json(json!({"buckets": points(buckets)})))
}

fn points(counts: impl IntoIterator<Item = (i64, Count)>) -> Value {
    let point = |(at, count): (i64, Count)| json!({"bucket": instant(at), "good": count.good, "total": count.total});
    counts.into_iter().map(point).collect()
}

/// The counts of each hour, without those that have none.
fn by_hour(slices: &Slices) -> Slices {
    let mut hours = Slices::new();
    for (at, count) in slices.iter().filter(|(_, count)| count.total > 0) {
        *hours.entry(align(*at, 3600)).or_default() += *count;
    }
    hours
}
