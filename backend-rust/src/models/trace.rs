//! Traces as the list of an organization shows them.

use std::cmp::Reverse;

use chrono::{DateTime, Utc};
use serde::Serialize;

/// Which traces to list.
pub struct TraceFilter {
    pub projects: Vec<String>,
    pub from: DateTime<Utc>,
    pub to: DateTime<Utc>,
    /// Only those with spans in at least two of the projects.
    pub across: bool,
    /// Only those with a span in this project.
    pub through: Option<String>,
    /// Text in the name of a request.
    pub search: String,
    pub service: String,
    /// One trace, unless it is empty.
    pub trace: String,
    pub failed: Option<bool>,
    /// In nanoseconds, where 0 is no limit.
    pub shortest: i64,
    pub longest: i64,
    pub slowest_first: bool,
}

#[derive(Debug, Default, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct Trace {
    pub trace_id: String,
    pub started_at: DateTime<Utc>,
    pub duration_ms: f64,
    /// The name and project of its first span.
    pub name: String,
    pub project_id: String,
    pub spans: i64,
    pub error: Option<Failure>,
    pub parts: Vec<Part>,
}

#[derive(Debug, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct Failure {
    pub project_id: String,
    pub service_name: String,
    pub message: String,
}

/// The time one service spent in a trace, in milliseconds from its start.
#[derive(Debug, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct Part {
    pub project_id: String,
    pub service_name: String,
    pub start_ms: f64,
    pub end_ms: f64,
    pub spans: i64,
    pub errors: i64,
    /// Nanoseconds since the Unix epoch.
    #[serde(skip)]
    pub start: i64,
    #[serde(skip)]
    pub end: i64,
}

impl Trace {
    pub fn of(mut parts: Vec<Part>) -> Self {
        parts.sort_by(|a, b| {
            let place = |part: &Part| (part.start, Reverse(part.end));
            let by_place = place(a).cmp(&place(b));
            by_place.then_with(|| a.service_name.cmp(&b.service_name))
        });
        let start = parts.first().map_or(0, |part| part.start);
        let end = parts.iter().map(|part| part.end).max().unwrap_or(start);
        let after = |at: i64| at.saturating_sub(start) as f64 / 1e6;
        for part in &mut parts {
            (part.start_ms, part.end_ms) = (after(part.start), after(part.end));
        }
        Self {
            started_at: DateTime::from_timestamp_nanos(start),
            duration_ms: after(end),
            spans: parts.iter().map(|part| part.spans).sum(),
            parts,
            ..Self::default()
        }
    }
}
