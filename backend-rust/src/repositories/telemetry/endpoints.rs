//! Requests that endpoints answered.

use serde_json::Value;

use crate::db::telemetry::{Inserts, Result, params};

/// A request to store.
pub struct NewRequest<'a> {
    pub id: &'a str,
    pub project: &'a str,
    pub trace: &'a str,
    pub span: &'a str,
    /// The span it is in, empty for the root of a trace. The SDKs before OpenTelemetry know none.
    pub parent: Option<&'a str>,
    pub endpoint: &'a str,
    pub duration: i64,
    pub recorded_at: &'a str,
    pub status: i16,
    pub body_size: i32,
    pub client_ip: &'a str,
    pub attributes: Value,
    pub version: &'a str,
    pub server: &'a str,
    pub is_stream: bool,
}

pub fn insert(rows: &Inserts, request: NewRequest) -> Result<()> {
    let Some(parent) = request.parent else {
        return rows.add(
            "endpoints_v2",
            "id,project_id,trace_id,span_id,endpoint,duration,recorded_at,status_code,body_size,client_ip,attributes,app_version,server_name,is_stream",
            params![
                request.id,
                request.project,
                request.trace,
                request.span,
                request.endpoint,
                request.duration,
                request.recorded_at,
                request.status,
                request.body_size,
                request.client_ip,
                request.attributes,
                request.version,
                request.server,
                request.is_stream
            ],
        );
    };
    rows.add(
        "endpoints_v2",
        "id,project_id,trace_id,span_id,parent_span_id,endpoint,duration,recorded_at,status_code,body_size,client_ip,attributes,app_version,server_name,is_stream,is_root",
        params![
            request.id,
            request.project,
            request.trace,
            request.span,
            parent,
            request.endpoint,
            request.duration,
            request.recorded_at,
            request.status,
            request.body_size,
            request.client_ip,
            request.attributes,
            request.version,
            request.server,
            request.is_stream,
            parent.is_empty()
        ],
    )
}
