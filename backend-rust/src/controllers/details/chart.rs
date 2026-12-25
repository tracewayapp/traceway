//! The stacked chart of endpoints: the five highest in a metric over time, and the rest together.

use std::sync::Arc;

use axum::{Json, extract::State};
use chrono::{DateTime, Utc};
use serde::{Deserialize, Serialize};

use super::method;
use crate::{
    app::App,
    db::telemetry::{self, QUANTILES, params_from_iter, quantile},
    error::{Result, invalid},
    middleware::extract::Body,
    models::{project::Project, run::Kind},
    monitoring,
    repositories::telemetry::{
        quantiles::{percentile, runs},
        scope::Scope,
    },
};

const SHOWN: usize = 5;
const REST: &str = "Other";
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

#[derive(Default, Serialize)]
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
    scope.and("e.is_stream=0", []);
    let db = app.view(None)?;
    let measure = Measure {
        db: &db,
        scope,
        quantile: match request.metric_type.as_str() {
            "p50" => Some(0.5),
            "p95" => Some(0.95),
            "p99" => Some(0.99),
            _ => None,
        },
    };

    let tail = format!("ORDER BY v DESC LIMIT {SHOWN}");
    let mut top = measure.read("0", kind.column(), &[], &tail)?;
    if top.is_empty() {
        return Ok(Json(Chart::default()));
    }
    top.sort_by(|(.., a), (.., b)| b.total_cmp(a));
    top.truncate(SHOWN);
    let mut endpoints: Vec<_> = top.into_iter().map(|(_, name, _)| name).collect();
    let category = format!(
        "CASE {}ELSE '{REST}' END",
        "WHEN e.endpoint=? THEN ? ".repeat(endpoints.len())
    );
    let names: Vec<_> = endpoints
        .iter()
        .flat_map(|name| [name.clone(), name.clone()])
        .collect();
    let points = measure.read(&telemetry::bucket(step), &category, &names, "ORDER BY b,c")?;
    if points.iter().any(|(_, name, _)| name == REST) && !endpoints.iter().any(|name| name == REST)
    {
        endpoints.push(REST.into());
    }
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

struct Measure<'a> {
    db: &'a telemetry::Connection,
    scope: Scope,
    /// The quantile of the durations, or without one the time spent in all requests.
    quantile: Option<f64>,
}

impl Measure<'_> {
    /// The metric in milliseconds by `bucket` and `name`, whose parameters are `bound`.
    fn read(
        &self,
        bucket: &str,
        name: &str,
        bound: &[String],
        tail: &str,
    ) -> Result<Vec<(i64, String, f64)>> {
        let from = &self.scope.from;
        let args = [bound, &self.scope.args].concat();
        if let Some(q) = self.quantile
            && !QUANTILES
        {
            let mut points = vec![];
            let sql = format!("SELECT {bucket},{name},e.duration {from}");
            runs(self.db, &sql, &args, |bucket, name, sorted| {
                points.push((bucket, name, percentile(sorted, q) / 1e6));
            })?;
            return Ok(points);
        }
        let metric = match self.quantile {
            Some(q) => quantile("e.duration", q),
            None if cfg!(feature = "pgch") => "count(*)*quantile(0.5)(e.duration)".into(),
            None => "count(*)*avg(e.duration)".into(),
        };
        let sql = format!(
            "SELECT {bucket} AS b,{name} AS c,{metric}/1000000.0 AS v {from} GROUP BY b,c {tail}"
        );
        Ok(self
            .db
            .prepare(&sql)?
            .query_map(params_from_iter(args.iter()), |row| {
                Ok((row.get(0)?, row.get(1)?, row.get(2)?))
            })?
            .collect::<telemetry::Result<_>>()?)
    }
}
