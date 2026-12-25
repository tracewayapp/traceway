//! Calls of AI models, and what they add up to by name, conversation and user.

use std::collections::BTreeSet;

use chrono::{DateTime, Utc};
use serde::{Deserialize, Serialize};
use serde_json::Value;

use super::page::Page;

/// Which rows a list shows, and in what order. The lists add their own filters to it.
#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct Search {
    #[serde(default)]
    pub from_date: DateTime<Utc>,
    pub to_date: DateTime<Utc>,
    pub pagination: Page,
    #[serde(default)]
    pub order_by: String,
    #[serde(default)]
    pub sort_direction: String,
    #[serde(default)]
    pub search: String,
}

impl Search {
    pub fn ascending(&self) -> bool {
        self.sort_direction == "asc"
    }
}

/// A call of a model.
#[derive(Serialize)]
#[serde(rename_all = "camelCase")]
pub struct Call {
    pub id: String,
    pub project_id: String,
    pub recorded_at: DateTime<Utc>,
    pub duration: i64,
    pub status_code: i64,
    pub model: String,
    pub response_model: String,
    pub provider: String,
    pub operation: String,
    pub input_tokens: i64,
    pub output_tokens: i64,
    pub total_tokens: i64,
    pub cached_tokens: i64,
    pub reasoning_tokens: i64,
    pub input_cost: f64,
    pub output_cost: f64,
    pub total_cost: f64,
    pub trace_name: String,
    pub user_id: String,
    pub finish_reason: String,
    pub server_name: String,
    pub app_version: String,
    pub storage_key: String,
    pub attributes: Value,
    pub trace_id: String,
    pub span_id: String,
    #[serde(skip_serializing_if = "String::is_empty")]
    pub parent_span_id: String,
    pub is_root: bool,
    pub conversation_id: String,
    pub tool_call_count: i64,
    pub tool_names: Vec<String>,
    pub flagged: bool,
    pub flagged_terms: Vec<String>,
}

/// The calls of one trace name.
#[derive(Serialize)]
#[serde(rename_all = "camelCase")]
pub struct Group {
    pub trace_name: String,
    pub count: i64,
    pub p50_duration: i64,
    pub p95_duration: i64,
    pub avg_duration: i64,
    pub total_tokens: i64,
    pub total_cost: f64,
    pub avg_input_tokens: f64,
    pub avg_output_tokens: f64,
    pub last_seen: DateTime<Utc>,
    pub has_root: bool,
    pub has_non_root: bool,
}

/// All calls of a trace name in the range. Durations are in milliseconds.
#[derive(Serialize)]
#[serde(rename_all = "camelCase")]
pub struct CallStats {
    pub count: i64,
    pub avg_duration: f64,
    pub median_duration: f64,
    pub p95_duration: f64,
    pub total_tokens: i64,
    pub total_cost: f64,
    pub avg_input_tokens: f64,
    pub avg_output_tokens: f64,
    /// Calls per minute.
    pub throughput: f64,
}

#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct ConversationSearch {
    #[serde(flatten)]
    pub base: Search,
    #[serde(default)]
    pub user_id: String,
    #[serde(default)]
    pub model: String,
    #[serde(default)]
    pub tool_name: String,
    #[serde(default)]
    pub flagged_only: bool,
}

#[derive(Serialize)]
#[serde(rename_all = "camelCase")]
pub struct Conversation {
    pub conversation_id: String,
    pub user_id: String,
    pub turns: i64,
    pub total_tokens: i64,
    pub total_cost: f64,
    pub tool_call_count: i64,
    pub tool_names: BTreeSet<String>,
    pub models: BTreeSet<String>,
    pub flagged: bool,
    pub flagged_terms: BTreeSet<String>,
    pub first_seen: DateTime<Utc>,
    pub last_seen: DateTime<Utc>,
}

/// What sets a conversation apart from the others in the range.
#[derive(Serialize)]
pub struct Thresholds {
    #[serde(rename = "p95Cost")]
    pub cost: f64,
    #[serde(rename = "p95Turns")]
    pub turns: f64,
}

/// What the conversations in the range can be filtered by.
#[derive(Serialize)]
pub struct Facets {
    pub models: Vec<String>,
    pub tools: BTreeSet<String>,
}

#[derive(Serialize)]
#[serde(rename_all = "camelCase")]
pub struct User {
    pub user_id: String,
    pub conversation_count: i64,
    pub total_calls: i64,
    pub avg_turns: f64,
    pub min_turns: i64,
    pub median_turns: f64,
    pub avg_cost_per_conversation: f64,
    pub total_cost: f64,
    pub flagged_conversation_count: i64,
    pub total_tokens: i64,
    pub last_seen: DateTime<Utc>,
}
