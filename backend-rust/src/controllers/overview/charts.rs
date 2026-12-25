//! The charts of a project's requests, errors, servers and runtime.

use std::{
    collections::{BTreeMap, BTreeSet},
    sync::Arc,
};

use axum::{Json, extract::State};
use chrono::{DateTime, TimeDelta, Utc};
use serde::Serialize;

use super::{Average, Point, Points, trend};
use crate::{
    app::App,
    controllers::account::Project,
    db::telemetry,
    error::{Result, invalid},
    middleware::extract::Query,
    monitoring,
    time::{date, stamp},
};

struct Metric {
    id: &'static str,
    name: &'static str,
    unit: &'static str,
    /// The name of its metric points. What has none is counted from requests and exceptions.
    points: &'static str,
    /// From where on a value is a warning, and from where on it is critical.
    limits: Option<(f64, f64)>,
    span: &'static str,
}

const REQUESTS: usize = 0;
const EXCEPTIONS: usize = 1;
const RESPONSE_TIME: usize = 2;
const ERROR_RATE: usize = 3;
const CPU: usize = 4;
const MEMORY: usize = 5;
const RUNTIME: usize = 7;
const GC_PAUSE: usize = 10;
const COUNT: usize = 11;

const METRICS: [Metric; COUNT] = [
    Metric {
        id: "requests",
        name: "Requests",
        unit: "count",
        points: "",
        limits: Some((100., 10.)),
        span: "loading requests trend",
    },
    Metric {
        id: "exceptions",
        name: "Exceptions",
        unit: "count",
        points: "",
        limits: Some((10., 50.)),
        span: "loading exceptions trend",
    },
    Metric {
        id: "avg_response_time",
        name: "Avg Response Time (ms)",
        unit: "ms",
        points: "",
        limits: Some((200., 500.)),
        span: "loading avg response time",
    },
    Metric {
        id: "error_rate",
        name: "Error Rate (%)",
        unit: "%",
        points: "",
        limits: Some((2., 5.)),
        span: "loading error rate",
    },
    Metric {
        id: "cpu_usage",
        name: "CPU Usage (%)",
        unit: "%",
        points: "cpu.used_pcnt",
        limits: Some((70., 90.)),
        span: "loading cpu usage",
    },
    Metric {
        id: "memory_usage",
        name: "Memory Usage (MB)",
        unit: "MB",
        points: "mem.used",
        limits: Some((700., 900.)),
        span: "loading memory usage",
    },
    Metric {
        id: "memory_total",
        name: "Total Memory (MB)",
        unit: "MB",
        points: "mem.total",
        limits: None,
        span: "loading total memory",
    },
    Metric {
        id: "go_routines",
        name: "Go Routines",
        unit: "",
        points: "go.go_routines",
        limits: Some((5_000., 10_000.)),
        span: "loading go routines",
    },
    Metric {
        id: "heap_objects",
        name: "Heap Objects",
        unit: "",
        points: "go.heap_objects",
        limits: Some((500_000., 1_000_000.)),
        span: "loading heap objects",
    },
    Metric {
        id: "num_gc",
        name: "GC Cycles",
        unit: "",
        points: "go.num_gc",
        limits: None,
        span: "loading gc cycles",
    },
    Metric {
        id: "gc_pause",
        name: "GC Pause (ms)",
        unit: "ms",
        points: "go.gc_pause",
        limits: None,
        span: "loading gc pause",
    },
];

#[derive(Serialize)]
#[serde(rename_all = "lowercase")]
enum Status {
    Healthy,
    Warning,
    Critical,
}

impl Metric {
    fn status(&self, value: f64) -> Status {
        let Some((warning, critical)) = self.limits else {
            return Status::Healthy;
        };
        // Few requests are the bad news.
        let past = |limit| {
            if critical < warning {
                value < limit
            } else {
                value > limit
            }
        };
        if past(critical) {
            Status::Critical
        } else if past(warning) {
            Status::Warning
        } else {
            Status::Healthy
        }
    }
}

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

/// What a project reported in a range.
#[derive(Default)]
struct Snapshot {
    /// The points of each metric, by server. Those that are counted have the server "".
    series: [BTreeMap<String, Points>; COUNT],
    values: [Average; COUNT],
    servers: BTreeSet<String>,
}

/// The range that is shown and the one before it.
struct Snapshots {
    current: Snapshot,
    previous: Snapshot,
    now: DateTime<Utc>,
}

impl Snapshot {
    /// Counts what happened in an interval.
    fn count(&mut self, metric: usize, at: i64, count: i64) {
        let points = self.series[metric].entry(String::new()).or_default();
        points.insert(at, Average::of(count as f64));
        let total = &mut self.values[metric];
        *total = Average::of(total.sum + count as f64);
    }

    fn mean(&mut self, metric: usize, at: i64, value: Option<f64>) {
        if let Some(value) = value {
            let points = self.series[metric].entry(String::new()).or_default();
            points.insert(at, Average::of(value));
            self.values[metric].add(value, 1);
        }
    }

    /// Reads the range from `from` to `to`, in intervals of `step` seconds. The series only have the
    /// `servers` that are asked for, if any are.
    fn read(
        db: &telemetry::Connection,
        project: &str,
        [from, to]: [DateTime<Utc>; 2],
        step: i64,
        servers: &str,
    ) -> Result<Self> {
        let mut found = Self::default();
        let args = [project, &stamp(from), &stamp(to)];
        let interval = telemetry::bucket(step);
        let within = "WHERE project_id=? AND recorded_at BETWEEN ? AND ?";
        let sql = format!(
            "SELECT {interval} AS slot,count(*),avg(CASE WHEN is_stream=0 THEN duration END)/1000000.,
            avg(CASE WHEN status_code>=500 THEN 100. ELSE 0. END) FROM endpoints_v2 {within} GROUP BY slot"
        );
        telemetry::collect(db, &sql, args, |row| {
            let at = row.get(0)?;
            found.count(REQUESTS, at, row.get(1)?);
            found.mean(RESPONSE_TIME, at, row.get(2)?);
            found.mean(ERROR_RATE, at, row.get(3)?);
            Ok(())
        })?;
        let sql =
            format!("SELECT {interval} AS slot,count(*) FROM exceptions_v2 {within} GROUP BY slot");
        telemetry::collect(db, &sql, args, |row| {
            found.count(EXCEPTIONS, row.get(0)?, row.get(1)?);
            Ok(())
        })?;
        let sql = format!(
            "SELECT {interval} AS slot,name,{} AS server,avg(value),count(*) FROM metric_points {within}
            GROUP BY slot,name,server",
            server_name()
        );
        telemetry::collect(db, &sql, args, |row| {
            let server = row.get::<_, Option<String>>(2)?.unwrap_or_default();
            if !server.is_empty() {
                found.servers.insert(server.clone());
            }
            let name: String = row.get(1)?;
            let named = |metric: &Metric| !name.is_empty() && metric.points == name;
            let Some(metric) = METRICS.iter().position(named) else {
                return Ok(());
            };
            let mut value: f64 = row.get(3)?;
            if metric == GC_PAUSE {
                value /= 1e6;
            }
            let count = row.get(4)?;
            found.values[metric].add(value, count);
            if servers.is_empty() || servers.split(',').any(|wanted| wanted == server) {
                let points = found.series[metric].entry(server).or_default();
                points.entry(row.get(0)?).or_default().add(value, count);
            }
            Ok(())
        })?;
        Ok(found)
    }
}

fn server_name() -> &'static str {
    if cfg!(feature = "pgch") {
        "tags['server_name']"
    } else if cfg!(feature = "duckdb") {
        "json_extract_string(tags,'$.server_name')"
    } else {
        "json_extract(tags,'$.server_name')"
    }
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
            current: Snapshot::read(&db, &project.id, [from, to], step, servers)?,
            previous: Snapshot::read(&db, &project.id, [before, from], step, "")?,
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
