//! Charts of log records: how many of each level, and the values of one numeric attribute.

use std::{
    sync::Arc,
    time::{Duration, Instant},
};

use axum::{Json, extract::State};
use chrono::{DateTime, Utc};
use serde::{Deserialize, Serialize};

use super::{
    LEVEL_SQL,
    selection::{Selection, attributes},
};
use crate::{
    app::App,
    db::telemetry::{self, params_from_iter},
    error::{Error, Result, err, validation},
    middleware::extract::Body,
    models::{
        chart::{Distribution, Series},
        project::Project,
    },
    monitoring,
    repositories::telemetry::charts::{Chart, Measure, interval},
};

const PATIENCE: Duration = Duration::from_secs(30);
const MAX_KEY: usize = 256;

#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct HistogramRequest {
    #[serde(flatten)]
    pub selection: Selection,
    #[serde(default)]
    max_buckets: i64,
}

#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct SeriesRequest {
    #[serde(flatten)]
    selection: Selection,
    #[serde(default)]
    attribute: Attribute,
    #[serde(default)]
    max_buckets: i64,
}

#[derive(Deserialize)]
pub struct DistributionRequest {
    #[serde(flatten)]
    selection: Selection,
    #[serde(default)]
    attribute: Attribute,
    #[serde(default)]
    bins: i64,
}

#[derive(Default, Deserialize)]
#[serde(default)]
struct Attribute {
    scope: String,
    key: String,
}

#[derive(Serialize)]
#[serde(rename_all = "camelCase")]
pub struct Histogram {
    interval_seconds: i64,
    total: i64,
    buckets: Vec<Bucket>,
}

/// How many records of each level there are in one interval.
#[derive(Default, Serialize)]
struct Bucket {
    start: Option<DateTime<Utc>>,
    fatal: i64,
    error: i64,
    warn: i64,
    info: i64,
    debug: i64,
    trace: i64,
    unknown: i64,
}

impl Bucket {
    /// The count of a level as `LEVEL_SQL` numbers them.
    fn level(&mut self, level: i64) -> &mut i64 {
        match level {
            6 => &mut self.fatal,
            5 => &mut self.error,
            4 => &mut self.warn,
            3 => &mut self.info,
            2 => &mut self.debug,
            1 => &mut self.trace,
            _ => &mut self.unknown,
        }
    }
}

pub fn histogram(
    State(app): State<Arc<App>>,
    project: Project,
    Body(request): Body<HistogramRequest>,
) -> Result<Json<Histogram>> {
    let selection = &request.selection;
    selection.check_range()?;
    let (sql, args) = selection.records(&app, &project)?;
    let _loading = monitoring::span("loading log histogram");
    note(
        selection,
        Some(("logs.histogram_step_seconds", request.step())),
    );
    Ok(Json(request.read(&*app.view(None)?, &sql, &args)?))
}

impl HistogramRequest {
    /// The seconds of an interval.
    fn step(&self) -> i64 {
        let Selection {
            from_date, to_date, ..
        } = self.selection;
        interval(from_date, to_date, self.max_buckets)
    }

    /// Counts the records that pass the test `sql`.
    pub fn read(
        &self,
        db: &telemetry::Connection,
        sql: &str,
        args: &[String],
    ) -> Result<Histogram> {
        let step = self.step();
        let first = self.selection.from_date.timestamp().div_euclid(step);
        let last = self.selection.to_date.timestamp().div_euclid(step);
        let mut buckets: Vec<_> = (first..=last)
            .map(|slot| Bucket {
                start: DateTime::from_timestamp(slot * step, 0),
                ..Bucket::default()
            })
            .collect();
        let slot = telemetry::bucket_of("timestamp", step);
        let mut statement = db.prepare(&format!(
            "SELECT {slot} AS slot,{LEVEL_SQL} AS level,count(*) FROM log_records WHERE {sql} GROUP BY slot,level"
        ))?;
        let mut rows = statement.query(params_from_iter(args))?;
        let mut total = 0;
        while let Some(row) = rows.next()? {
            let slot = row.get::<_, i64>(0)?.div_euclid(step) - first;
            let bucket = usize::try_from(slot)
                .ok()
                .and_then(|at| buckets.get_mut(at));
            if let Some(bucket) = bucket {
                let count = row.get(2)?;
                *bucket.level(row.get(1)?) = count;
                total += count;
            }
        }
        Ok(Histogram {
            interval_seconds: step,
            total,
            buckets,
        })
    }
}

pub fn series(
    State(app): State<Arc<App>>,
    project: Project,
    Body(request): Body<SeriesRequest>,
) -> Result<Json<Series>> {
    let SeriesRequest {
        selection,
        attribute,
        max_buckets,
    } = request;
    let (from, to) = (selection.from_date, selection.to_date);
    chart(&app, &project, &selection, attribute, |chart| {
        let _charting = monitoring::span("charting log attribute");
        let step = interval(from, to, max_buckets);
        note(&selection, Some(("logs.chart_step_seconds", step)));
        chart.series(from, to, max_buckets)
    })
    .map(Json)
}

pub fn distribution(
    State(app): State<Arc<App>>,
    project: Project,
    Body(request): Body<DistributionRequest>,
) -> Result<Json<Distribution>> {
    let DistributionRequest {
        selection,
        attribute,
        bins,
    } = request;
    chart(&app, &project, &selection, attribute, |chart| {
        let _charting = monitoring::span("charting log attribute distribution");
        note(&selection, None);
        chart.distribution(bins)
    })
    .map(Json)
}

fn chart<T>(
    app: &App,
    project: &Project,
    selection: &Selection,
    attribute: Attribute,
    read: impl FnOnce(Chart) -> Result<T>,
) -> Result<T> {
    selection.check_range()?;
    let measure = attribute.measure()?;
    let (sql, args) = selection.records(app, project)?;
    let until = Instant::now() + PATIENCE;
    let late = || {
        err(
            504,
            "Charting this attribute took too long. Narrow the time range or add a filter.",
        )
    };
    read(Chart {
        db: &*app.view(Some(until))?,
        source: format!("log_records WHERE {sql}"),
        args,
        time: "timestamp",
        measure,
        settings: "",
        failed: &|error| Error::from(error).or_overdue(until, late()),
    })
}

/// Notes on the current span what is charted.
fn note(selection: &Selection, step: Option<(&str, i64)>) {
    monitoring::attr("logs.range_seconds", &selection.range_seconds());
    if let Some((name, seconds)) = step {
        monitoring::attr(name, &seconds.to_string());
    }
    monitoring::attr("logs.attribute_filter_count", &selection.filter_count());
}

impl Attribute {
    fn measure(self) -> Result<Measure> {
        let Some(column) = attributes(&self.scope) else {
            return Err(validation("attribute.scope must be resource, scope or log"));
        };
        if self.key.is_empty() {
            return Err(validation("attribute.key is required"));
        }
        if self.key.len() > MAX_KEY {
            return Err(validation(&format!(
                "attribute.key must be at most {MAX_KEY} bytes"
            )));
        }
        Ok(Measure::Attribute {
            column,
            key: self.key,
        })
    }
}
