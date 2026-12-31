//! The stacked chart of endpoints: the five highest in a metric over time, and the rest together.

use std::sync::Arc;

use axum::{Json, extract::State};
use chrono::{DateTime, Utc};
use serde::{Deserialize, Serialize};

use super::method;
use crate::{
    app::App,
    error::{Result, invalid},
    middleware::extract::Body,
    models::{project::Project, run::Kind},
    monitoring,
    repositories::telemetry::{endpoint_chart, scope::Scope},
};

const DEFAULT_STEP: i64 = 300;

#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct Request {
    /// The beginning, when it is left out.
    #[serde(default)]
    from_date: DateTime<Utc>,
    to_date: DateTime<Utc>,
    #[serde(default)]
    metric_type: String,
    #[serde(default)]
    interval_minutes: i64,
    #[serde(default)]
    search: String,
    #[serde(default)]
    root_filter: String,
    #[serde(default)]
    method_filter: String,
}

#[derive(Serialize)]
pub struct Chart {
    endpoints: Vec<String>,
    series: Vec<Point>,
}

#[derive(Serialize)]
struct Point {
    timestamp: Option<DateTime<Utc>>,
    endpoint: String,
    value: f64,
}

pub fn read(
    State(app): State<Arc<App>>,
    project: Project,
    Body(request): Body<Request>,
) -> Result<Json<Chart>> {
    let method = method(&request.method_filter)?;
    let step = match request.interval_minutes {
        ..1 => DEFAULT_STEP,
        minutes => minutes.checked_mul(60).ok_or_else(invalid)?,
    };
    let _loading = monitoring::span("loading stacked chart");
    let kind = Kind::Endpoint;
    let mut scope = Scope::new(
        kind.table(),
        &project.id,
        request.from_date,
        request.to_date,
    );
    scope.filter(
        kind.column(),
        &request.search,
        &request.root_filter,
        &method,
    );
    let db = app.view(None)?;
    let (endpoints, points) = endpoint_chart::read(
        &db,
        scope,
        match request.metric_type.as_str() {
            "p50" => Some(0.5),
            "p95" => Some(0.95),
            "p99" => Some(0.99),
            _ => None,
        },
        step,
    )?;
    let series = points
        .into_iter()
        .map(|(bucket, endpoint, value)| Point {
            timestamp: DateTime::from_timestamp(bucket, 0),
            endpoint,
            value,
        })
        .collect();
    Ok(Json(Chart { endpoints, series }))
}
