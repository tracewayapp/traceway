//! What a project's dashboard charts: its requests, errors, servers and runtime.

use std::collections::{BTreeMap, BTreeSet};

use serde::Serialize;

use super::trend::{Average, Points};

pub struct Metric {
    pub id: &'static str,
    pub name: &'static str,
    pub unit: &'static str,
    /// The name of its metric points. What has none is counted from requests and exceptions.
    pub points: &'static str,
    /// From where on a value is a warning, and from where on it is critical.
    pub limits: Option<(f64, f64)>,
    pub span: &'static str,
}

pub const REQUESTS: usize = 0;
pub const EXCEPTIONS: usize = 1;
pub const RESPONSE_TIME: usize = 2;
pub const ERROR_RATE: usize = 3;
pub const CPU: usize = 4;
pub const MEMORY: usize = 5;
pub const RUNTIME: usize = 7;
pub const GC_PAUSE: usize = 10;
pub const COUNT: usize = 11;

pub const METRICS: [Metric; COUNT] = [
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
pub enum Status {
    Healthy,
    Warning,
    Critical,
}

impl Metric {
    pub fn status(&self, value: f64) -> Status {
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

/// What a project reported in a range.
#[derive(Default)]
pub struct Snapshot {
    /// The points of each metric, by server. Those that are counted have the server "".
    pub series: [BTreeMap<String, Points>; COUNT],
    pub values: [Average; COUNT],
    pub servers: BTreeSet<String>,
}

impl Snapshot {
    /// Counts what happened in an interval.
    pub fn count(&mut self, metric: usize, at: i64, count: i64) {
        let points = self.series[metric].entry(String::new()).or_default();
        points.insert(at, Average::of(count as f64));
        let total = &mut self.values[metric];
        *total = Average::of(total.sum + count as f64);
    }

    pub fn mean(&mut self, metric: usize, at: i64, value: Option<f64>) {
        if let Some(value) = value {
            let points = self.series[metric].entry(String::new()).or_default();
            points.insert(at, Average::of(value));
            self.values[metric].add(value, 1);
        }
    }
}
