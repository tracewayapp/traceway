//! Which services called which, and the databases, queues and hosts they called.

use chrono::{DateTime, Utc};
use serde::Serialize;

/// Where the spans of a map come from.
pub enum Source<'a> {
    Range(DateTime<Utc>, DateTime<Utc>),
    /// One trace, and the times to look for it between.
    Trace {
        id: &'a str,
        from: &'a str,
        to: &'a str,
    },
}

#[derive(Debug, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct ServiceMap {
    pub nodes: Vec<Node>,
    pub edges: Vec<Edge>,
    /// The share of the traces that was read, 1 for all of them.
    pub sampled_share: f64,
    pub truncated: bool,
}

#[derive(Clone, Copy, Debug, PartialEq, Eq, Serialize)]
#[serde(rename_all = "lowercase")]
pub enum Kind {
    Service,
    Database,
    Queue,
    Host,
}

/// A service that reported spans, or something a service called that did not.
#[derive(Debug, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct Node {
    pub id: String,
    pub kind: Kind,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub project_id: Option<String>,
    pub name: String,
    /// The database or messaging system, such as postgresql or kafka.
    #[serde(skip_serializing_if = "String::is_empty")]
    pub system: String,
    pub calls: i64,
    pub errors: i64,
    /// The requests that started here, with nothing above them.
    pub roots: i64,
    pub p95_ms: f64,
}

#[derive(Debug, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct Edge {
    pub from: String,
    pub to: String,
    pub calls: i64,
    pub errors: i64,
    pub avg_ms: f64,
    /// One span of the connection, on the map of a single trace.
    #[serde(skip_serializing_if = "Option::is_none")]
    pub span_id: Option<String>,
}
