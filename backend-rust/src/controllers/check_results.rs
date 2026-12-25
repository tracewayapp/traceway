//! What the runs of the monitors found: their history, charts and uptime.

use std::{collections::HashMap, sync::Arc};

use axum::{
    Json, Router,
    extract::{Path, State},
    routing::post,
};
use chrono::{DateTime, TimeDelta, Utc};
use serde::{Deserialize, Serialize};
use serde_json::{Value, json};

use super::checks::Check;
use crate::{
    app::App,
    db::telemetry,
    error::{Result, err, internal},
    middleware::{
        endpoint::{Role, allow},
        extract::Body,
    },
    models::{
        page::{Page, Paginated},
        project::Project,
    },
    time::{display_date, stamp},
};

pub fn routes() -> Router<Arc<App>> {
    use Role::Project;
    Router::new()
        .route(
            "/api/synthetics/checks/{id}/results",
            post(allow(Project, history).agents_read()),
        )
        .route(
            "/api/synthetics/checks/{id}/series",
            post(allow(Project, chart).agents_read()),
        )
        .route(
            "/api/synthetics/overview",
            post(allow(Project, overview).agents_read()),
        )
}

/// The last day unless a request says otherwise.
#[derive(Clone, Copy, Default, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct Range {
    from_date: Option<DateTime<Utc>>,
    to_date: Option<DateTime<Utc>>,
}

impl Range {
    pub fn last(days: i64) -> Self {
        Self {
            from_date: Some(Utc::now() - TimeDelta::days(days)),
            to_date: None,
        }
    }

    fn bounds(self) -> (String, String) {
        let now = Utc::now();
        let from = self.from_date.unwrap_or(now - TimeDelta::days(1));
        (stamp(from), stamp(self.to_date.unwrap_or(now)))
    }
}

#[derive(Clone, Copy, Default, Deserialize)]
#[serde(rename_all = "lowercase")]
enum Status {
    #[default]
    #[serde(rename = "")]
    Any,
    Up,
    Down,
    Missed,
}

impl Status {
    fn condition(self) -> &'static str {
        match self {
            Self::Any => "",
            Self::Up => "AND status='up'",
            Self::Down => "AND status='down'",
            Self::Missed => "AND status='missed'",
        }
    }
}

#[derive(Deserialize)]
struct History {
    #[serde(flatten)]
    range: Range,
    #[serde(default)]
    status: String,
    pagination: Page,
}

#[derive(Serialize)]
#[serde(rename_all = "camelCase")]
struct Run {
    run_id: i64,
    check_type: String,
    recorded_at: String,
    executed_at: String,
    status: String,
    latency_ms: f64,
    status_code: i64,
    error_message: String,
    executed_by: String,
    screenshot_key: String,
    output_key: String,
    tls_days_remaining: i64,
}

fn history(
    State(app): State<Arc<App>>,
    project: Project,
    Path(id): Path<i64>,
    Body(input): Body<History>,
) -> Result<Json<Paginated<Run>>> {
    let page = input.pagination.check()?;
    let status: Status = serde_json::from_value(Value::String(input.status))
        .map_err(|_| err(400, "Invalid status filter"))?;
    let (from, to) = input.range.bounds();
    let rows = format!(
        "FROM check_results WHERE project_id=?1 AND check_id=?2 AND recorded_at BETWEEN ?3 AND ?4 {}",
        status.condition()
    );
    let store = app.view(None)?;
    let total = store.query_row(
        &format!("SELECT count(*) {rows}"),
        telemetry::params![project.id, id, from, to],
        |row| row.get::<_, i64>(0),
    )?;
    let data = store
        .prepare(&format!(
            "SELECT * {rows} ORDER BY recorded_at DESC LIMIT {} OFFSET {}",
            page.size(),
            page.offset()
        ))?
        .query_map(telemetry::params![project.id, id, from, to], |row| {
            Ok(Run {
                run_id: row.get("run_id")?,
                check_type: row.get("check_type")?,
                recorded_at: display_date(row.get("recorded_at")?),
                executed_at: display_date(row.get("executed_at")?),
                status: row.get("status")?,
                latency_ms: row.get("latency_ms")?,
                status_code: row.get("status_code")?,
                error_message: row.get("error_message")?,
                executed_by: row.get("executed_by")?,
                screenshot_key: row.get("screenshot_key")?,
                output_key: row.get("output_key")?,
                tls_days_remaining: row.get("tls_days_remaining")?,
            })
        })?
        .collect::<telemetry::Result<_>>()?;
    Ok(Json(Paginated {
        data,
        pagination: page.of(usize::try_from(total).map_err(internal)?),
    }))
}

/// How many runs of each kind there were, and how long they took.
const COUNTS: &str = "count(*),
    CAST(sum(CASE WHEN status='up' THEN 1 ELSE 0 END) AS BIGINT),
    CAST(sum(CASE WHEN status='missed' THEN 1 ELSE 0 END) AS BIGINT),
    coalesce(avg(CASE WHEN status<>'missed' THEN latency_ms END),0),
    coalesce(max(CASE WHEN status<>'missed' THEN latency_ms END),0)";

/// The runs that started within one step of a chart.
#[derive(Serialize)]
#[serde(rename_all = "camelCase")]
pub struct Bucket {
    bucket: DateTime<Utc>,
    pub total: i64,
    pub up: i64,
    pub missed: i64,
    pub avg_latency_ms: f64,
    pub max_latency_ms: f64,
}

pub fn series(
    app: &App,
    (project, check): (&str, i64),
    range: Range,
    minutes: i64,
) -> Result<Vec<Bucket>> {
    let (from, to) = range.bounds();
    let bucket = telemetry::bucket(minutes * 60);
    let buckets = app
        .view(None)?
        .prepare(&format!(
            "SELECT {bucket} AS bucket,{COUNTS} FROM check_results
            WHERE project_id=? AND check_id=? AND recorded_at BETWEEN ? AND ? GROUP BY bucket ORDER BY bucket"
        ))?
        .query_map(telemetry::params![project, check, from, to], |row| {
            Ok(Bucket {
                bucket: DateTime::from_timestamp(row.get(0)?, 0).unwrap_or_default(),
                total: row.get(1)?,
                up: row.get(2)?,
                missed: row.get(3)?,
                avg_latency_ms: row.get(4)?,
                max_latency_ms: row.get(5)?,
            })
        })?
        .collect::<telemetry::Result<_>>()?;
    Ok(buckets)
}

#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
struct Chart {
    #[serde(flatten)]
    range: Range,
    #[serde(default)]
    interval_minutes: i64,
}

fn chart(
    State(app): State<Arc<App>>,
    project: Project,
    Path(id): Path<i64>,
    Body(input): Body<Chart>,
) -> Result<Json<Value>> {
    let minutes = match input.interval_minutes {
        ..1 => 5,
        minutes => minutes.min(1440),
    };
    let series = series(&app, (&project.id, id), input.range, minutes)?;
    Ok(Json(json!({"series": series})))
}

/// The runs of a monitor in a range.
#[derive(Serialize)]
#[serde(rename_all = "camelCase")]
pub struct Aggregates {
    total: i64,
    up: i64,
    down: i64,
    missed: i64,
    avg_latency_ms: f64,
}

/// A monitor with the results of a range, or without any if it did not run then.
#[derive(Serialize)]
pub struct Summary {
    #[serde(flatten)]
    check: Check,
    aggregates: Option<Aggregates>,
}

impl Summary {
    pub fn all(app: &App, project: &str, range: Range) -> Result<Vec<Self>> {
        let mut aggregates = aggregates(app, project, range)?;
        let checks = Check::all(&*app.read()?, project)?;
        let summary = |check: Check| Self {
            aggregates: aggregates.remove(&check.id),
            check,
        };
        Ok(checks.into_iter().map(summary).collect())
    }

    /// When the results cannot be read.
    pub fn without_results(app: &App, project: &str) -> Result<Vec<Self>> {
        let checks = Check::all(&*app.read()?, project)?;
        let summary = |check| Self {
            check,
            aggregates: None,
        };
        Ok(checks.into_iter().map(summary).collect())
    }
}

fn aggregates(app: &App, project: &str, range: Range) -> Result<HashMap<i64, Aggregates>> {
    let (from, to) = range.bounds();
    let aggregates = app
        .view(None)?
        .prepare(&format!(
            "SELECT check_id,{COUNTS} FROM check_results
            WHERE project_id=? AND recorded_at BETWEEN ? AND ? GROUP BY check_id"
        ))?
        .query_map(telemetry::params![project, from, to], |row| {
            let (total, up, missed): (i64, i64, i64) = (row.get(1)?, row.get(2)?, row.get(3)?);
            let aggregates = Aggregates {
                total,
                up,
                down: total - up - missed,
                missed,
                avg_latency_ms: row.get(4)?,
            };
            Ok((row.get(0)?, aggregates))
        })?
        .collect::<telemetry::Result<_>>()?;
    Ok(aggregates)
}

fn overview(
    State(app): State<Arc<App>>,
    project: Project,
    Body(range): Body<Range>,
) -> Result<Json<Value>> {
    let checks = Summary::all(&app, &project.id, range)?;
    Ok(Json(json!({"checks": checks})))
}
