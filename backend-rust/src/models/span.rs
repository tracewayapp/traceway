//! Spans, and what is left out of the ones that are too many or too large.

use chrono::{DateTime, Utc};
use serde::{Serialize, Serializer};
use serde_json::value::RawValue;

use crate::time::{display_date, stamp};

/// A span in a list or a trace. Its attributes come from a second read, if at all.
#[derive(Debug, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct Span {
    pub project_id: String,
    pub trace_id: String,
    pub span_id: String,
    #[serde(skip_serializing_if = "String::is_empty")]
    pub parent_span_id: String,
    pub name: String,
    #[serde(serialize_with = "exact")]
    pub start_time: DateTime<Utc>,
    pub duration: i64,
    pub recorded_at: String,
    #[serde(skip_serializing_if = "is_zero")]
    pub span_kind: i32,
    #[serde(skip_serializing_if = "is_zero")]
    pub status_code: i32,
    #[serde(skip_serializing_if = "String::is_empty")]
    pub service_name: String,
    #[serde(skip_serializing_if = "String::is_empty")]
    pub scope_name: String,
    #[serde(skip_serializing_if = "String::is_empty")]
    pub db_statement: String,
    #[serde(skip_serializing_if = "String::is_empty")]
    pub http_status: String,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub attributes: Option<Box<RawValue>>,
    #[serde(skip_serializing_if = "std::ops::Not::not")]
    pub attributes_omitted: bool,
}

fn exact<S: Serializer>(at: &DateTime<Utc>, serializer: S) -> Result<S::Ok, S::Error> {
    serializer.serialize_str(&display_date(stamp(*at)))
}

fn is_zero(number: &i32) -> bool {
    *number == 0
}

/// The ID of a trace in the spelling it is stored in.
pub fn stored_trace(id: &str) -> String {
    id.trim().replace('-', "").to_lowercase()
}

pub fn valid_trace(id: &str) -> bool {
    id.len() == 32 && valid_span(id) && !id.trim_matches('0').is_empty()
}

/// Natively sent spans have IDs as long as a trace's.
pub fn valid_span(id: &str) -> bool {
    matches!(id.len(), 16 | 32) && id.bytes().all(|byte| byte.is_ascii_hexdigit())
}

#[derive(Clone, Copy, Debug, PartialEq, Eq, Serialize)]
#[serde(rename_all = "snake_case")]
pub enum State {
    Complete,
    Partial,
    Unavailable,
}

/// Why a graph is not complete.
#[derive(Clone, Copy, Debug, PartialEq, Eq, Serialize)]
#[serde(rename_all = "snake_case")]
pub enum Reason {
    ReadLimit,
    RowLimit,
    MostImportant,
    AttributesUnavailable,
    AttributeBudget,
    AttributeSize,
}

#[derive(Debug, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct Status {
    pub state: State,
    #[serde(skip_serializing_if = "Vec::is_empty")]
    pub reasons: Vec<Reason>,
    #[serde(skip_serializing_if = "none_omitted")]
    pub omitted_attributes: usize,
}

fn none_omitted(omitted: &usize) -> bool {
    *omitted == 0
}

impl Status {
    pub fn unavailable() -> Self {
        Self {
            state: State::Unavailable,
            ..Self::of(vec![Reason::ReadLimit])
        }
    }

    /// Partial for any of `reasons`, else complete.
    pub fn of(reasons: Vec<Reason>) -> Self {
        let state = if reasons.is_empty() {
            State::Complete
        } else {
            State::Partial
        };
        Self {
            state,
            reasons,
            omitted_attributes: 0,
        }
    }

    pub fn omit(&mut self, span: &mut Span, reason: Reason) {
        span.attributes_omitted = true;
        self.state = State::Partial;
        self.omitted_attributes += 1;
        if !self.reasons.contains(&reason) {
            self.reasons.push(reason);
        }
    }
}

#[derive(Debug, Serialize)]
pub struct Graph {
    #[serde(rename = "spanGraphStatus")]
    pub status: Status,
    pub spans: Vec<Span>,
}
