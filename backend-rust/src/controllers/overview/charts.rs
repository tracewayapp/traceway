//! The charts of a project's requests, errors, servers and runtime.

use std::{collections::BTreeSet, sync::Arc};

use axum::{Json, extract::State};
use chrono::{DateTime, TimeDelta, Utc};
use serde::Serialize;

use crate::{
    app::App,
    error::{Result, invalid},
    middleware::extract::Query,
    models::{
        project::Project,
        project_snapshot::{
            COUNT, CPU, EXCEPTIONS, MEMORY, METRICS, REQUESTS, RUNTIME, Snapshot, Status,
        },
        trend::{Average, Point, Points, trend},
    },
    monitoring,
    repositories::telemetry::project_snapshots,
    time::date,
};

#[derive(Serialize)]
struct Chart {
    id: &'static str,
    name: &'static str,
    value: f64,
    unit: &'static str,
    trend: Vec<Point>,
    #[serde(skip_serializing_if = "Vec::is_empty")]
    servers: Vec<ServerChart>,
    #[serde(rename = "change24h")]
    change: f64,
    status: Status,
}

#[derive(Serialize)]
#[serde(rename_all = "camelCase")]
struct ServerChart {
    server_name: String,
    value: f64,
    trend: Vec<Point>,
}

#[derive(Serialize)]
#[serde(rename_all = "camelCase")]
pub(super) struct Charts {
    metrics: Vec<Chart>,
    #[serde(skip_serializing_if = "Option::is_none")]
    available_servers: Option<BTreeSet<String>>,
    last_updated: DateTime<Utc>,
}

/// The range that is shown and the one before it.
struct Snapshots {
    current: Snapshot,
    previous: Snapshot,
    now: DateTime<Utc>,
}

fn change(value: f64, previous: f64) -> f64 {
    if previous > 0. {
        100. * (value - previous) / previous
    } else {
        0.
    }
}

impl Snapshots {
    /// The range a request asks for, which is the last day where it does not say.
    fn read(app: &App, project: &Project, query: &Query) -> Result<Self> {
        let now = Utc::now();
        let from = date(query.text("fromDate")).unwrap_or(now - TimeDelta::days(1));
        let to = date(query.text("toDate")).unwrap_or(now);
        let step = match (to - from).num_hours() {
            ..2 => 60,
            2..12 => 300,
            12..48 => 900,
            48..168 => 3600,
            _ => 14400,
        };
        let before = from.checked_sub_signed(to - from).ok_or_else(invalid)?;
        let servers = query.text("servers");
        let db = app.view(None)?;
        Ok(Self {
            current: project_snapshots::read(&db, &project.id, [from, to], step, servers)?,
            previous: project_snapshots::read(&db, &project.id, [before, from], step, "")?,
            now,
        })
    }

    fn chart(&self, index: usize) -> Chart {
        let metric = &METRICS[index];
        let _loading = monitoring::span(metric.span);
        let mut points = Points::new();
        let mut latest = Average::default();
        let mut servers = Vec::new();
        for (server, series) in &self.current.series[index] {
            let value = series.last_key_value().map_or(0., |(_, last)| last.get());
            latest.add(value, 1);
            for (&at, average) in series {
                points.entry(at).or_default().add(average.get(), 1);
            }
            if !metric.points.is_empty() {
                servers.push(ServerChart {
                    server_name: server.clone(),
                    value,
                    trend: trend(series),
                });
            }
        }
        let value = if matches!(index, REQUESTS | EXCEPTIONS) {
            self.current.values[index].get()
        } else {
            latest.get()
        };
        Chart {
            id: metric.id,
            name: metric.name,
            value,
            unit: metric.unit,
            trend: trend(&points),
            servers,
            change: change(value, self.previous.values[index].get()),
            status: metric.status(value),
        }
    }

    fn charts(self, metrics: std::ops::Range<usize>) -> Charts {
        Charts {
            metrics: metrics.map(|metric| self.chart(metric)).collect(),
            available_servers: Some(self.current.servers),
            last_updated: self.now,
        }
    }
}

pub(super) fn dashboard(
    State(app): State<Arc<App>>,
    project: Project,
    query: Query,
) -> Result<Json<Charts>> {
    Ok(Json(
        Snapshots::read(&app, &project, &query)?.charts(REQUESTS..COUNT),
    ))
}

pub(super) fn application(
    State(app): State<Arc<App>>,
    project: Project,
    query: Query,
) -> Result<Json<Charts>> {
    Ok(Json(
        Snapshots::read(&app, &project, &query)?.charts(RUNTIME..COUNT),
    ))
}

pub(super) fn server(
    State(app): State<Arc<App>>,
    project: Project,
    query: Query,
) -> Result<Json<Charts>> {
    Ok(Json(
        Snapshots::read(&app, &project, &query)?.charts(CPU..RUNTIME),
    ))
}

pub(super) fn requests(
    State(app): State<Arc<App>>,
    project: Project,
    query: Query,
) -> Result<Json<Charts>> {
    let charts = Snapshots::read(&app, &project, &query)?.charts(REQUESTS..CPU);
    Ok(Json(Charts {
        available_servers: None,
        ..charts
    }))
}

#[derive(Serialize)]
#[serde(rename_all = "camelCase")]
pub(super) struct Totals {
    requests: Total,
    exceptions: Total,
    memory_usage: Total,
    cpu_usage: Total,
}

#[derive(Serialize)]
#[serde(rename_all = "camelCase")]
struct Total {
    current: f64,
    previous: f64,
    percent_change: f64,
}

pub(super) fn totals(
    State(app): State<Arc<App>>,
    project: Project,
    query: Query,
) -> Result<Json<Totals>> {
    let snapshots = Snapshots::read(&app, &project, &query)?;
    let total = |metric: usize, span| {
        let _loading = monitoring::span(span);
        let current = snapshots.current.values[metric].get();
        let previous = snapshots.previous.values[metric].get();
        Total {
            current,
            previous,
            percent_change: change(current, previous),
        }
    };
    Ok(Json(Totals {
        requests: total(REQUESTS, "loading requests stats"),
        exceptions: total(EXCEPTIONS, "loading exceptions stats"),
        memory_usage: total(MEMORY, "loading ram usage"),
        cpu_usage: total(CPU, "loading cpu usage"),
    }))
}
