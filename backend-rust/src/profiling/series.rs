//! A type of profile over time, as a whole or by server, version or label.

use std::{collections::BTreeMap, sync::Arc};

use axum::{Json, extract::State};
use chrono::{DateTime, Utc};
use serde::{Deserialize, Serialize};

use crate::controllers::profiles::read::{Samples, TABLE, labels_in};
use crate::{
    app::App,
    controllers::account::Project,
    db::telemetry,
    error::{Result, err},
    middleware::extract::Body,
};

#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct Request {
    #[serde(flatten)]
    samples: Samples,
    #[serde(default)]
    interval_minutes: i32,
    /// Per second rather than per interval.
    #[serde(default)]
    normalize: bool,
}

#[derive(Deserialize)]
pub struct BreakdownRequest {
    #[serde(flatten)]
    series: Request,
    #[serde(default)]
    dimension: String,
    #[serde(default)]
    limit: i64,
}

#[derive(Serialize)]
pub struct Point {
    timestamp: Option<DateTime<Utc>>,
    value: f64,
}

#[derive(Serialize)]
pub struct Series {
    key: String,
    points: Vec<Point>,
}

/// A sum of samples and how many they are.
#[derive(Clone, Copy, Default)]
struct Sum {
    value: f64,
    count: usize,
}

impl Sum {
    fn add(&mut self, value: f64) {
        self.value += value;
        self.count += 1;
    }

    fn mean(self) -> f64 {
        self.value / self.count as f64
    }
}

#[derive(Default)]
struct Totals {
    whole: Sum,
    /// By the second an interval starts at.
    intervals: BTreeMap<i64, Sum>,
}

/// What tells the lines of a chart apart.
enum Dimension<'a> {
    AppVersion,
    ServerName,
    Label(&'a str),
}

impl<'a> Dimension<'a> {
    fn parse(name: &'a str) -> Option<Self> {
        match name {
            "app_version" => Some(Self::AppVersion),
            "server_name" => Some(Self::ServerName),
            _ => {
                let label = name.strip_prefix("label:").filter(|key| !key.is_empty());
                label.map(Self::Label)
            }
        }
    }
}

impl Request {
    fn step(&self) -> i64 {
        i64::from(self.interval_minutes).max(1) * 60
    }

    /// The samples added up, by `dimension` if there is one. What has no value for it is left out.
    fn totals(
        &self,
        app: &App,
        project: Project,
        dimension: Option<Dimension>,
    ) -> Result<BTreeMap<String, Totals>> {
        let step = self.step();
        let columns = format!(
            "s.labels,s.value,{},s.app_version,s.server_name",
            telemetry::epoch("s.start_time")
        );
        let mut totals = BTreeMap::<_, Totals>::new();
        let db = app.view(None)?;
        self.samples.read(&db, project.id, &columns, TABLE, |row| {
            let mut labels = labels_in(row, 0)?;
            if !self.samples.have(&labels) {
                return Ok(());
            }
            let key = match dimension {
                None => String::new(),
                Some(Dimension::AppVersion) => row.get(3)?,
                Some(Dimension::ServerName) => row.get(4)?,
                Some(Dimension::Label(key)) => labels.remove(key).unwrap_or_default(),
            };
            if dimension.is_some() && key.is_empty() {
                return Ok(());
            }
            let value = row.get::<_, i64>(1)? as f64;
            let interval = row.get::<_, i64>(2)?.div_euclid(step) * step;
            let total = totals.entry(key).or_default();
            total.whole.add(value);
            total.intervals.entry(interval).or_default().add(value);
            Ok(())
        })?;
        Ok(totals)
    }

    fn points(&self, totals: &Totals) -> Vec<Point> {
        let scale = if self.normalize {
            self.step() as f64
        } else {
            1.
        };
        let intervals = totals.intervals.iter();
        let points = intervals.map(|(&at, sum)| Point {
            timestamp: DateTime::from_timestamp(at, 0),
            value: if self.samples.is_gauge {
                sum.mean()
            } else {
                sum.value / scale
            },
        });
        points.collect()
    }
}

pub fn read(
    State(app): State<Arc<App>>,
    project: Project,
    Body(request): Body<Request>,
) -> Result<Json<Vec<Point>>> {
    request.samples.check(&app, &project.id)?;
    let totals = request.totals(&app, project, None)?;
    let points = totals.values().flat_map(|totals| request.points(totals));
    Ok(Json(points.collect()))
}

pub fn breakdown(
    State(app): State<Arc<App>>,
    project: Project,
    Body(request): Body<BreakdownRequest>,
) -> Result<Json<Vec<Series>>> {
    let BreakdownRequest {
        series,
        dimension,
        limit,
    } = request;
    if dimension.is_empty() {
        return Err(err(400, "serviceName, type and dimension are required"));
    }
    series.samples.check(&app, &project.id)?;
    let dimension = Dimension::parse(&dimension).ok_or_else(|| {
        let message = "dimension must be app_version, server_name or label:<key>";
        err(400, message)
    })?;
    let limit = if limit < 1 { 8 } else { limit.min(20) };
    let totals = series.totals(&app, project, Some(dimension))?;
    let mut totals: Vec<_> = totals.into_iter().collect();
    let size = |totals: &Totals| {
        if series.samples.is_gauge {
            totals.whole.mean()
        } else {
            totals.whole.value
        }
    };
    totals.sort_by(|(_, a), (_, b)| size(b).total_cmp(&size(a)));
    totals.truncate(limit as usize);
    let lines = totals.into_iter().map(|(key, totals)| Series {
        points: series.points(&totals),
        key,
    });
    Ok(Json(lines.collect()))
}
