//! What a trace is made of besides its spans.

use chrono::{DateTime, Utc};
use serde::Serialize;
use serde_json::Value;

use super::{
    ai_trace::Call,
    run::Run,
    span::{Span, Status},
};

/// An exception or a message on a span.
#[derive(Clone, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct TraceException {
    pub exception_hash: String,
    pub stack_trace: String,
    /// In whole seconds.
    pub recorded_at: String,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub id: Option<String>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub attributes: Option<Value>,
}

/// What a span is stored as besides a span.
#[derive(Serialize)]
#[serde(rename_all = "camelCase")]
pub enum Entity {
    Endpoint(Run),
    Task(Run),
    AiTrace(Box<Call>),
    Exception(TraceException),
}

#[derive(Serialize)]
#[serde(rename_all = "camelCase")]
pub struct Node {
    pub project_id: String,
    pub project_name: String,
    pub trace_type: &'static str,
    pub trace_id: String,
    pub span_id: String,
    #[serde(flatten)]
    pub entity: Entity,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub parent_entity_span_id: Option<String>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub exception: Option<TraceException>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub span_graph_status: Option<Status>,
    pub spans: Vec<Span>,
    #[serde(skip)]
    pub at: DateTime<Utc>,
}
