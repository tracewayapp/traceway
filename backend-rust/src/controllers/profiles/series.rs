//! A type of profile over time, as a whole or by server, version or label.

use std::{collections::BTreeMap, sync::Arc};

use axum::{Json, extract::State};
use chrono::{DateTime, Utc};
use serde::{Deserialize, Serialize};

use crate::{
    app::App,
    error::{Result, err},
    middleware::extract::Body,
    models::{
        profile::{Dimension, Samples, Totals},
        project::Project,
    },
    repositories::telemetry::profiles,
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

impl Request {
    fn step(&self) -> i64 {
        i64::from(self.interval_minutes).max(1) * 60
    }

    fn totals(
        &self,
        app: &App,
        project: &str,
        dimension: Option<Dimension>,
    ) -> Result<BTreeMap<String, Totals>> {
        let db = app.view(None)?;
        profiles::totals(&db, project, &self.samples, dimension, self.step())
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
    let totals = request.totals(&app, &project.id, None)?;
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
    let totals = series.totals(&app, &project.id, Some(dimension))?;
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
