//! The servers of an organization, from what they reported in the last half hour.

use std::{
    cmp::Reverse,
    collections::{BTreeMap, HashMap},
    sync::Arc,
};

use axum::{
    Json,
    extract::{Path, State},
};
use chrono::{DateTime, Duration, Utc};
use serde::Serialize;
use serde_json::Value;

use super::{Average, Point, Points, incomplete, trend};
use crate::{app::App, db::telemetry, error::Result, monitoring, time::stamp};

/// The metrics below come from the OpenTelemetry agent, and from the SDKs before it.
const METRICS: &str = "'cpu.used_pcnt','mem.total','mem.used','system.cpu.utilization',
    'system.memory.utilization','system.filesystem.utilization','system.network.io'";
const WINDOW: Duration = Duration::minutes(30);
/// Seconds between two points of a trend.
const STEP: i64 = 120;

#[derive(Serialize)]
#[serde(rename_all = "camelCase")]
pub(super) struct Servers {
    servers: Vec<Server>,
    /// Whether those of some project are missing.
    partial: bool,
    refreshed_at: DateTime<Utc>,
}

#[derive(Serialize)]
#[serde(rename_all = "camelCase")]
struct Server {
    server_name: String,
    project_id: String,
    project_name: String,
    cpu_pct: Option<f64>,
    memory_pct: Option<f64>,
    disk_pct: Option<f64>,
    network_rx_bps: Option<f64>,
    network_tx_bps: Option<f64>,
    last_reported_at: DateTime<Utc>,
    trend: Vec<Point>,
    telemetry_source: Source,
    dashboard_id: Option<i64>,
    host_name: String,
    host_id: String,
    host_arch: String,
    os_type: String,
    os_description: String,
    cloud_provider: String,
    cloud_region: String,
    k8s_cluster_name: String,
    k8s_node_name: String,
}

#[derive(Serialize)]
#[serde(rename_all = "lowercase")]
enum Source {
    Otel,
    Sdk,
}

struct Project {
    id: String,
    name: String,
    /// The dashboard of the OpenTelemetry agent, if the project has it.
    dashboard: Option<i64>,
}

pub(super) fn list(
    State(app): State<Arc<App>>,
    Path(organization): Path<i64>,
) -> Result<Json<Servers>> {
    let projects = {
        let db = app.read()?;
        let mut statement = db.prepare(
            "SELECT p.id,p.name,(SELECT d.id FROM dashboards d JOIN project_dashboards a ON d.id=a.dashboard_id
                WHERE a.project_id=p.id AND d.template_key='traceway-otel-agent' ORDER BY a.position,d.id LIMIT 1)
            FROM projects p WHERE p.organization_id=? ORDER BY p.name",
        )?;
        let projects = statement.query_map([organization], |row| {
            Ok(Project {
                id: row.get(0)?,
                name: row.get(1)?,
                dashboard: row.get(2)?,
            })
        })?;
        projects.collect::<rusqlite::Result<Vec<_>>>()?
    };
    let now = Utc::now();
    let mut servers = Vec::new();
    let mut partial = false;
    for project in projects {
        let id = &project.id;
        let span = format!("org overview servers: project {id}");
        match monitoring::spanned(&span, &[], || hosts(&app, id, now)) {
            Ok(hosts) => {
                let hosts = hosts.into_iter();
                servers.extend(hosts.filter_map(|(name, host)| host.server(name, &project)));
            }
            Err(e) => {
                incomplete(&format!("load server metrics for project {id}"), &e);
                partial = true;
            }
        }
    }
    servers.sort_by_key(|server| Reverse(server.last_reported_at));
    Ok(Json(Servers {
        servers,
        partial,
        refreshed_at: now,
    }))
}

type Tags = HashMap<String, String>;

/// The latest report of the CPU, which lists a server, dates it and describes its host.
type Report = Option<(DateTime<Utc>, Tags)>;

#[derive(Default)]
struct Host {
    otel: Report,
    sdk: Report,
    cpu: Points,
    /// The share of the time the CPU had nothing to do.
    idle: Points,
    memory: Points,
    memory_used: Points,
    memory_total: Points,
    /// The fullest disk, of those that can be written to and of all.
    disk: Points,
    any_disk: Points,
    /// The last value of each minute of a counter, by direction and device.
    network: BTreeMap<(String, String), BTreeMap<i64, f64>>,
}

fn hosts(app: &App, project: &str, now: DateTime<Utc>) -> Result<BTreeMap<String, Host>> {
    let sql = format!(
        "SELECT {},name,tags,value,recorded_at FROM metric_points
        WHERE project_id=? AND recorded_at BETWEEN ? AND ? AND name IN ({METRICS})
        ORDER BY metric_points.recorded_at",
        telemetry::epoch("recorded_at")
    );
    let args = [project.to_owned(), stamp(now - WINDOW), stamp(now)];
    let mut hosts = BTreeMap::<_, Host>::new();
    telemetry::collect(&*app.view(None)?, &sql, args, |row| {
        let tags: Value = row.get(2)?;
        let tags: Tags = serde_json::from_value(tags).unwrap_or_default();
        let Some(server) = tags.get("server_name").filter(|name| !name.is_empty()) else {
            return Ok(());
        };
        let host = hosts.entry(server.clone()).or_default();
        let (at, value): (i64, f64) = (row.get(0)?, row.get(3)?);
        let name: String = row.get(1)?;
        // The current minute is not over: the last value of its counters is not known yet.
        if name == "system.network.io" && at / 60 >= now.timestamp() / 60 {
            return Ok(());
        }
        let seen = telemetry::time(row.get(4)?)?;
        host.add(&name, seen, at, value, tags);
        Ok(())
    })?;
    Ok(hosts)
}

impl Host {
    fn add(&mut self, metric: &str, seen: DateTime<Utc>, at: i64, value: f64, mut tags: Tags) {
        let tag = |key: &str| tags.get(key).map_or("", String::as_str);
        let slot = at.div_euclid(STEP) * STEP;
        let average = |points: &mut Points| points.entry(slot).or_default().add(value, 1);
        let fullest = |points: &mut Points| {
            let most = points.entry(slot).or_insert(Average::of(value));
            *most = Average::of(most.get().max(value));
        };
        match metric {
            "system.cpu.utilization" => {
                if tag("state") == "idle" {
                    average(&mut self.idle);
                }
                self.otel = Some((seen, tags));
            }
            "cpu.used_pcnt" => {
                average(&mut self.cpu);
                self.sdk = Some((seen, tags));
            }
            "system.memory.utilization" if tag("state") == "used" => average(&mut self.memory),
            "system.filesystem.utilization" if tag("mode") == "rw" => fullest(&mut self.disk),
            "system.filesystem.utilization" => fullest(&mut self.any_disk),
            "system.network.io" => {
                let mut take = |key| tags.remove(key).unwrap_or_default();
                let series = (take("direction"), take("device"));
                let minutes = self.network.entry(series).or_default();
                minutes.insert(at / 60, value);
            }
            "mem.total" => average(&mut self.memory_total),
            "mem.used" => average(&mut self.memory_used),
            _ => {}
        }
    }

    /// The bytes a second of all devices, between the last two minutes of each.
    fn rate(&self, direction: &str) -> Option<f64> {
        let devices = self.network.iter().filter(|((d, _), _)| d == direction);
        let rates = devices.filter_map(|(_, minutes)| {
            let mut latest = minutes.iter().rev();
            let ((to, last), (from, before)) = (latest.next()?, latest.next()?);
            Some((last - before).max(0.) / (60 * (to - from)) as f64)
        });
        rates.reduce(|a, b| a + b)
    }

    /// The server this host is, unless it did not report its CPU.
    fn server(self, name: String, project: &Project) -> Option<Server> {
        let source = if self.otel.is_some() {
            Source::Otel
        } else {
            Source::Sdk
        };
        let reports = [&self.otel, &self.sdk].into_iter().flatten();
        let last_reported_at = reports.map(|(seen, _)| *seen).max()?;
        let used = self
            .idle
            .iter()
            .map(|(&at, idle)| (at, Average::of(100. - percent(idle.get()))));
        let used: Points = used.collect();
        let cpu = if used.is_empty() { &self.cpu } else { &used };
        let of_total = || {
            let total = last(&self.memory_total).filter(|total| *total > 0.)?;
            Some((last(&self.memory_used)? / total * 100.).clamp(0., 100.))
        };
        let disk = last(&self.disk).or_else(|| last(&self.any_disk));
        let (_, tags) = self.otel.as_ref().or(self.sdk.as_ref())?;
        let tag = |key| tags.get(key).cloned().unwrap_or_default();
        Some(Server {
            server_name: name,
            project_id: project.id.clone(),
            project_name: project.name.clone(),
            cpu_pct: last(cpu).map(|value| value.clamp(0., 100.)),
            memory_pct: last(&self.memory).map(percent).or_else(of_total),
            disk_pct: disk.map(percent),
            network_rx_bps: self.rate("receive"),
            network_tx_bps: self.rate("transmit"),
            last_reported_at,
            trend: trend(cpu),
            telemetry_source: source,
            dashboard_id: project.dashboard,
            host_name: tag("host.name"),
            host_id: tag("host.id"),
            host_arch: tag("host.arch"),
            os_type: tag("os.type"),
            os_description: tag("os.description"),
            cloud_provider: tag("cloud.provider"),
            cloud_region: tag("cloud.region"),
            k8s_cluster_name: tag("k8s.cluster.name"),
            k8s_node_name: tag("k8s.node.name"),
        })
    }
}

fn last(points: &Points) -> Option<f64> {
    points.last_key_value().map(|(_, average)| average.get())
}

/// A fraction, or what some collectors already send as a percentage.
fn percent(value: f64) -> f64 {
    (if value <= 1. { value * 100. } else { value }).clamp(0., 100.)
}
