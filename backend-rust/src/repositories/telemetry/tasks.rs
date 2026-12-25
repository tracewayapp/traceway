//! Runs of background tasks.

use chrono::{DateTime, Utc};
use serde_json::Value;

use super::store::durations;
use crate::{
    db::telemetry::{self, params_from_iter},
    error::Result,
    time::stamp,
};

/// The runs of one task, or of all of them.
pub struct Runs {
    rows: String,
    values: Vec<String>,
}

impl Runs {
    pub fn during(
        project: &str,
        task: Option<&str>,
        from: DateTime<Utc>,
        to: DateTime<Utc>,
    ) -> Self {
        let mut rows = "tasks_v2 WHERE project_id=? AND recorded_at BETWEEN ? AND ?".to_owned();
        let mut values = vec![project.to_owned(), stamp(from), stamp(to)];
        if let Some(task) = task {
            rows += " AND task_name=?";
            values.push(task.to_owned());
        }
        Self { rows, values }
    }
}

/// A percentile of their durations in milliseconds, or `None` without any.
pub fn percentile(db: &telemetry::Connection, runs: &Runs, quantile: f64) -> Result<Option<f64>> {
    durations::percentile(db, &runs.rows, &runs.values, quantile)
}

pub fn count(db: &telemetry::Connection, runs: &Runs) -> Result<i64> {
    let total = db.query_row(
        &format!("SELECT count(*) FROM {}", runs.rows),
        params_from_iter(&runs.values),
        |row| row.get(0),
    )?;
    Ok(total)
}

/// How many of them had an exception.
pub fn count_failed(db: &telemetry::Connection, runs: &Runs) -> Result<i64> {
    let failed = db.query_row(
        &format!(
            "SELECT count(*) FROM (SELECT DISTINCT trace_id,span_id FROM exceptions_v2
            WHERE project_id=? AND trace_type='task' AND recorded_at BETWEEN ? AND ?
            AND (trace_id,span_id) IN (SELECT trace_id,span_id FROM {})) AS x",
            runs.rows
        ),
        params_from_iter(runs.values[..3].iter().chain(&runs.values)),
        |row| row.get(0),
    )?;
    Ok(failed)
}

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

pub fn insert(rows: &telemetry::Inserts, run: NewRun) -> telemetry::Result<()> {
    let Some(parent) = run.parent else {
        return rows.add(
            "tasks_v2",
            "id,project_id,trace_id,span_id,task_name,duration,recorded_at,client_ip,attributes,app_version,server_name",
            telemetry::params![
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
        telemetry::params![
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
