//! How much of each signal arrived.

use chrono::{DateTime, Utc};

use crate::{
    db::telemetry::{self, params},
    error::Result,
    time::stamp,
};

#[derive(Clone, Copy)]
pub enum Signal {
    Endpoints,
    Tasks,
    /// Errors and messages.
    Exceptions,
    Errors,
    Metrics,
}

impl Signal {
    fn rows(self) -> &'static str {
        match self {
            Self::Endpoints => "endpoints_v2 WHERE true",
            Self::Tasks => "tasks_v2 WHERE true",
            Self::Exceptions => "exceptions_v2 WHERE true",
            Self::Errors => "exceptions_v2 WHERE is_message=false",
            Self::Metrics => "metric_points WHERE true",
        }
    }
}

pub fn count(
    db: &telemetry::Connection,
    project: &str,
    signal: Signal,
    from: DateTime<Utc>,
    to: DateTime<Utc>,
) -> Result<i64> {
    let rows = signal.rows();
    let count = db.query_row(
        &format!("SELECT count(*) FROM {rows} AND project_id=? AND recorded_at BETWEEN ? AND ?"),
        params![project, stamp(from), stamp(to)],
        |row| row.get(0),
    )?;
    Ok(count)
}
