//! Runs of background tasks.

use serde_json::Value;

use crate::db::telemetry::{Inserts, Result, params};

/// A run to store.
pub struct NewRun<'a> {
    pub id: &'a str,
    pub project: &'a str,
    pub trace: &'a str,
    pub span: &'a str,
    /// The span it is in, empty for the root of a trace. The SDKs before OpenTelemetry know none.
    pub parent: Option<&'a str>,
    pub task: &'a str,
    pub duration: i64,
    pub recorded_at: &'a str,
    pub client_ip: &'a str,
    pub attributes: Value,
    pub version: &'a str,
    pub server: &'a str,
}

pub fn insert(rows: &Inserts, run: NewRun) -> Result<()> {
    let Some(parent) = run.parent else {
        return rows.add(
            "tasks_v2",
            "id,project_id,trace_id,span_id,task_name,duration,recorded_at,client_ip,attributes,app_version,server_name",
            params![
                run.id,
                run.project,
                run.trace,
                run.span,
                run.task,
                run.duration,
                run.recorded_at,
                run.client_ip,
                run.attributes,
                run.version,
                run.server
            ],
        );
    };
    rows.add(
        "tasks_v2",
        "id,project_id,trace_id,span_id,parent_span_id,task_name,duration,recorded_at,client_ip,attributes,app_version,server_name,is_root",
        params![
            run.id,
            run.project,
            run.trace,
            run.span,
            parent,
            run.task,
            run.duration,
            run.recorded_at,
            run.client_ip,
            run.attributes,
            run.version,
            run.server,
            parent.is_empty()
        ],
    )
}
