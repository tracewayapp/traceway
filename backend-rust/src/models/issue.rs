//! Issues and the exceptions they group.

use chrono::{DateTime, Utc};
use serde::{Deserialize, Serialize};
use serde_json::{Map, Value};

use super::page::Page;

/// Which issues a list is about.
#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct IssueFilter {
    /// The beginning, when it is left out.
    #[serde(default)]
    pub from_date: DateTime<Utc>,
    pub to_date: DateTime<Utc>,
    #[serde(default)]
    pub order_by: String,
    #[serde(default)]
    pub search: String,
    /// `messages`, `issues`, or both when it is something else.
    #[serde(default)]
    pub search_type: String,
    #[serde(default)]
    pub include_archived: bool,
    pub pagination: Page,
}

#[derive(Serialize)]
#[serde(rename_all = "camelCase")]
pub struct Issue {
    pub exception_hash: String,
    pub stack_trace: String,
    pub last_seen: String,
    pub first_seen: String,
    pub count: usize,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub hourly_trend: Option<Vec<Hour>>,
}

/// How often an issue occurred in one hour.
#[derive(Serialize)]
pub struct Hour {
    pub timestamp: String,
    pub count: u64,
}

#[derive(Serialize)]
#[serde(rename_all = "camelCase")]
pub struct Occurrence {
    pub id: String,
    pub project_id: String,
    pub trace_id: String,
    pub span_id: String,
    pub trace_type: String,
    pub exception_hash: String,
    pub stack_trace: String,
    pub recorded_at: String,
    pub attributes: Value,
    pub app_version: String,
    pub server_name: String,
    pub is_message: bool,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub session_id: Option<String>,
}

/// What an upload means for an issue.
#[derive(Clone, Copy, Default)]
pub struct State {
    /// It has no occurrence that the upload did not bring, counted from when it was archived.
    pub new: bool,
    pub archived: bool,
}

/// What an alert tells of an occurrence.
pub struct ReportedOccurrence {
    pub id: String,
    pub trace_id: String,
    pub span_id: String,
    pub stack_trace: String,
    pub recorded_at: String,
    pub app_version: String,
    pub server_name: String,
    pub attributes: Map<String, Value>,
}

/// The request, task run or AI call an exception happened in.
#[derive(Serialize)]
#[serde(rename_all = "camelCase")]
pub struct Owner {
    pub trace_type: &'static str,
    pub id: String,
    pub name: String,
    pub status_code: i64,
    pub duration: i64,
    pub recorded_at: String,
    pub trace_id: String,
}
