//! Requests to the endpoints of an application.

use chrono::{DateTime, Utc};

use super::store::durations;
use crate::{
    db::telemetry::{self, params_from_iter, tally},
    error::Result,
    models::endpoint::RequestCounts,
    time::stamp,
};

/// What an Apdex score is satisfied with, in nanoseconds. It tolerates twice that.
const SATISFIED: i64 = 750_000_000;

/// Requests of a project, or of one endpoint.
pub struct Requests {
    rows: String,
    values: Vec<String>,
}

impl Requests {
    pub fn during(project: &str, from: DateTime<Utc>, to: DateTime<Utc>) -> Self {
        Self {
            rows: "endpoints_v2 WHERE project_id=? AND recorded_at BETWEEN ? AND ?".into(),
            values: vec![project.to_owned(), stamp(from), stamp(to)],
        }
    }

    pub fn to(mut self, endpoint: &str) -> Self {
        self.rows += " AND endpoint=?";
        self.values.push(endpoint.into());
        self
    }

    /// A stream stays open for as long as somebody listens.
    pub fn without_streams(mut self) -> Self {
        self.rows += " AND is_stream=false";
        self
    }
}

pub fn count(db: &telemetry::Connection, requests: &Requests) -> Result<RequestCounts> {
    let tally = |test: &str| format!("coalesce({},0)", tally(test));
    let counts = db.query_row(
        &format!(
            "SELECT count(*),{},{},{} FROM {}",
            tally("status_code>=500"),
            tally(&format!("status_code<500 AND duration<={SATISFIED}")),
            tally(&format!(
                "status_code<500 AND duration>{SATISFIED} AND duration<={}",
                SATISFIED * 2
            )),
            requests.rows
        ),
        params_from_iter(&requests.values),
        |row| {
            Ok(RequestCounts {
                total: row.get(0)?,
                failed: row.get(1)?,
                satisfied: row.get(2)?,
                tolerated: row.get(3)?,
            })
        },
    )?;
    Ok(counts)
}

/// A percentile of their durations in milliseconds, or `None` without any.
pub fn percentile(
    db: &telemetry::Connection,
    requests: &Requests,
    quantile: f64,
) -> Result<Option<f64>> {
    durations::percentile(db, &requests.rows, &requests.values, quantile)
}
