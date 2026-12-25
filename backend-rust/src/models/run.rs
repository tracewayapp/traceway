//! What a server ran: the requests its endpoints answered and its tasks.

use serde::Serialize;
use serde_json::Value;

/// What a server runs and the dashboard lists by name.
#[derive(Clone, Copy, PartialEq, Eq, Debug)]
pub enum Kind {
    Endpoint,
    Task,
}

/// A request an endpoint answered, or a run of a task.
#[derive(Serialize)]
#[serde(rename_all = "camelCase")]
pub struct Run {
    pub id: String,
    pub project_id: String,
    #[serde(flatten)]
    pub name: Name,
    pub duration: i64,
    pub recorded_at: String,
    #[serde(rename = "clientIP")]
    pub client_ip: String,
    pub attributes: Value,
    pub app_version: String,
    pub server_name: String,
    pub trace_id: String,
    pub span_id: String,
    #[serde(skip_serializing_if = "String::is_empty")]
    pub parent_span_id: String,
    pub is_root: bool,
}

#[derive(Serialize)]
#[serde(untagged, rename_all_fields = "camelCase")]
pub enum Name {
    Endpoint {
        endpoint: String,
        status_code: i64,
        body_size: i64,
        is_stream: bool,
    },
    Task {
        task_name: String,
    },
}

/// Durations are in milliseconds. An endpoint that streams has none, and no Apdex.
#[derive(Serialize)]
#[serde(rename_all = "camelCase")]
pub struct RunStats {
    pub count: i64,
    pub avg_duration: f64,
    pub median_duration: f64,
    pub p95_duration: f64,
    pub p99_duration: f64,
    pub throughput: f64,
    #[serde(flatten)]
    pub endpoint: Option<EndpointStats>,
}

#[derive(Serialize)]
#[serde(rename_all = "camelCase")]
pub struct EndpointStats {
    pub apdex: f64,
    pub error_rate: f64,
    pub is_stream: bool,
}
