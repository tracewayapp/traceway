//! AI traces: one row per call of a model, and what they add up to by name, conversation and user.

mod calls;
mod conversations;
mod grouped;
pub mod ingest;
mod users;

use std::sync::Arc;

use axum::{Router, routing::post};
use chrono::{DateTime, Utc};
use serde::{Deserialize, Serialize};
use serde_json::{Value, json};

use crate::{
    app::App,
    error::Result,
    groups,
    http::{
        endpoint::{Role::Project, allow},
        page::Page,
    },
    json::from_client,
    storage, telemetry,
};

pub fn routes() -> Router<Arc<App>> {
    Router::new()
        .route(
            "/api/ai-traces/grouped",
            post(allow(Project, calls::grouped).agents_read()),
        )
        .route(
            "/api/ai-traces/trace",
            post(allow(Project, calls::list).agents_read()),
        )
        .route(
            "/api/ai-traces/{traceId}",
            post(allow(Project, calls::read).agents_read()),
        )
        .route(
            "/api/ai-conversations/grouped",
            post(allow(Project, conversations::grouped).agents_read()),
        )
        .route(
            "/api/ai-conversations/conversation",
            post(allow(Project, conversations::read).agents_read()),
        )
        .route(
            "/api/ai-users/grouped",
            post(allow(Project, users::grouped).agents_read()),
        )
}

/// Which rows a list shows, and in what order. The lists add their own filters to it.
#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
struct Search {
    #[serde(default)]
    from_date: DateTime<Utc>,
    to_date: DateTime<Utc>,
    pagination: Page,
    #[serde(default)]
    order_by: String,
    #[serde(default)]
    sort_direction: String,
    #[serde(default)]
    search: String,
}

impl Search {
    fn scope(&self, project: &str) -> groups::Scope {
        groups::Scope::new("ai_traces_v2", project, self.from_date, self.to_date)
    }

    fn ascending(&self) -> bool {
        self.sort_direction == "asc"
    }
}

/// A call of a model.
#[derive(Serialize)]
#[serde(rename_all = "camelCase")]
struct Call {
    id: String,
    project_id: String,
    recorded_at: DateTime<Utc>,
    duration: i64,
    status_code: i64,
    model: String,
    response_model: String,
    provider: String,
    operation: String,
    input_tokens: i64,
    output_tokens: i64,
    total_tokens: i64,
    cached_tokens: i64,
    reasoning_tokens: i64,
    input_cost: f64,
    output_cost: f64,
    total_cost: f64,
    trace_name: String,
    user_id: String,
    finish_reason: String,
    server_name: String,
    app_version: String,
    storage_key: String,
    attributes: Value,
    trace_id: String,
    span_id: String,
    #[serde(skip_serializing_if = "String::is_empty")]
    parent_span_id: String,
    is_root: bool,
    conversation_id: String,
    tool_call_count: i64,
    tool_names: Vec<String>,
    flagged: bool,
    flagged_terms: Vec<String>,
}

impl Call {
    fn read(row: &telemetry::Row) -> Result<Self> {
        Ok(Self {
            id: row.get("id")?,
            project_id: row.get("project_id")?,
            recorded_at: telemetry::time(row.get("recorded_at")?)?,
            duration: row.get("duration")?,
            status_code: row.get("status_code")?,
            model: row.get("model")?,
            response_model: row.get("response_model")?,
            provider: row.get("provider")?,
            operation: row.get("operation")?,
            input_tokens: row.get("input_tokens")?,
            output_tokens: row.get("output_tokens")?,
            total_tokens: row.get("total_tokens")?,
            cached_tokens: row.get("cached_tokens")?,
            reasoning_tokens: row.get("reasoning_tokens")?,
            input_cost: row.get("input_cost")?,
            output_cost: row.get("output_cost")?,
            total_cost: row.get("total_cost")?,
            trace_name: row.get("trace_name")?,
            user_id: row.get("user_id")?,
            finish_reason: row.get("finish_reason")?,
            server_name: row.get("server_name")?,
            app_version: row.get("app_version")?,
            storage_key: row.get("storage_key")?,
            attributes: row.get("attributes")?,
            trace_id: row.get("trace_id")?,
            span_id: row.get("span_id")?,
            parent_span_id: row.get("parent_span_id")?,
            is_root: row.get("is_root")?,
            conversation_id: row.get("conversation_id")?,
            tool_call_count: row.get("tool_call_count")?,
            tool_names: names(&row.get::<_, String>("tool_names")?).collect(),
            flagged: row.get("flagged")?,
            flagged_terms: names(&row.get::<_, String>("flagged_terms")?).collect(),
        })
    }

    /// The prompt and the completion, which are kept outside the database.
    fn payload(&self) -> Option<Payload> {
        if self.storage_key.is_empty() {
            return None;
        }
        from_client(&storage::read(&self.storage_key).ok()?).ok()
    }
}

#[derive(Default, Deserialize, Serialize)]
#[serde(default)]
struct Payload {
    input: String,
    output: String,
}

/// A call, for the pages that show it among other things.
pub fn row(row: &telemetry::Row) -> Result<Value> {
    Ok(json!(Call::read(row)?))
}

/// The names in a column that holds them separated by commas.
fn names(column: &str) -> impl Iterator<Item = String> {
    let names = column.split(',').filter(|name| !name.is_empty());
    names.map(str::to_owned)
}
