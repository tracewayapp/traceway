//! The servers of an organization, from what they reported lately.

use std::collections::{BTreeMap, HashMap};

use chrono::{DateTime, Utc};
use serde::Serialize;

use super::trend::{Average, Point, Points, trend};

/// Seconds between two points of a trend.
const STEP: i64 = 120;

#[derive(Serialize)]
#[serde(rename_all = "camelCase")]
pub struct Server {
    pub server_name: String,
    pub project_id: String,
    pub project_name: String,
    pub cpu_pct: Option<f64>,
    pub memory_pct: Option<f64>,
    pub disk_pct: Option<f64>,
    pub network_rx_bps: Option<f64>,
    pub network_tx_bps: Option<f64>,
    pub last_reported_at: DateTime<Utc>,
    pub trend: Vec<Point>,
    pub telemetry_source: Source,
    pub dashboard_id: Option<i64>,
    pub host_name: String,
    pub host_id: String,
    pub host_arch: String,
    pub os_type: String,
    pub os_description: String,
    pub cloud_provider: String,
    pub cloud_region: String,
    pub k8s_cluster_name: String,
    pub k8s_node_name: String,
}

#[derive(Serialize)]
#[serde(rename_all = "lowercase")]
pub enum Source {
    Otel,
    Sdk,
}

/// A project whose servers are listed.
pub struct AgentProject {
    pub id: String,
    pub name: String,
    /// The dashboard of the OpenTelemetry agent, if the project has it.
    pub dashboard: Option<i64>,
}

pub type Tags = HashMap<String, String>;

/// The latest report of the CPU, which lists a server, dates it and describes its host.
pub type Report = Option<(DateTime<Utc>, Tags)>;

#[derive(Default)]
pub struct Host {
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

impl Host {
    pub fn add(&mut self, metric: &str, seen: DateTime<Utc>, at: i64, value: f64, mut tags: Tags) {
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
    pub fn server(self, name: String, project: &AgentProject) -> Option<Server> {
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
