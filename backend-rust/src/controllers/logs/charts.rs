//! Charts of log records: how many of each level, and the values of one numeric attribute.

use std::{
    sync::Arc,
    time::{Duration, Instant},
};

use axum::{Json, extract::State};
use serde::Deserialize;

use crate::{
    app::App,
    db::telemetry,
    error::{Error, Result, err, validation},
    middleware::extract::Body,
    models::{
        chart::{Distribution, Series},
        log::{Histogram, Selection},
        project::Project,
    },
    monitoring,
    repositories::telemetry::{
        charts::{Chart, Measure, interval},
        logs::{self, Records},
    },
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

pub fn histogram(
    State(app): State<Arc<App>>,
    project: Project,
    Body(request): Body<HistogramRequest>,
) -> Result<Json<Histogram>> {
    let selection = &request.selection;
    selection.check_range()?;
    let records = selection.records(&app, &project)?;
    let _loading = monitoring::span("loading log histogram");
    note(
        selection,
        Some(("logs.histogram_step_seconds", request.step())),
    );
    Ok(Json(request.read(&*app.view(None)?, &records)?))
}

impl HistogramRequest {
    /// The seconds of an interval.
    fn step(&self) -> i64 {
        let Selection {
            from_date, to_date, ..
        } = self.selection;
        interval(from_date, to_date, self.max_buckets)
    }

    /// Counts the records.
    pub fn read(&self, db: &telemetry::Connection, records: &Records) -> Result<Histogram> {
        let range = (self.selection.from_date, self.selection.to_date);
        logs::histogram(db, records, range, self.step())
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
    let records = selection.records(app, project)?;
    let until = Instant::now() + PATIENCE;
    let late = || {
        err(
            504,
            "Charting this attribute took too long. Narrow the time range or add a filter.",
        )
    };
    read(logs::chart(
        &*app.view(Some(until))?,
        records,
        measure,
        &|error| Error::from(error).or_overdue(until, late()),
    ))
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
        let Some(column) = logs::attributes(&self.scope) else {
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
