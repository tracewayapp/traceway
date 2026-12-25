//! Runs of background tasks.

use chrono::{DateTime, Utc};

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
