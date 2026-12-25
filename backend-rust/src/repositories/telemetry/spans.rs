//! Stored spans as the dashboard gets them, and the SQL that picks the one row of each.

use chrono::{DateTime, TimeDelta, Utc};
#[cfg(feature = "duckdb")]
use duckdb::OptionalExt;
#[cfg(not(feature = "duckdb"))]
use rusqlite::OptionalExtension;

pub use super::store::spans::{END, PREVIEW, SETTINGS, START};
use crate::{
    db::telemetry::{self, params_from_iter},
    error::{Result, invalid},
    models::span::Span,
    time::{display_date, stamp},
};

/// The spans of `scope`, a test of `spans_v2`. A retried or split upload stores a span more than
/// once; of those the longest counts.
pub fn winning(scope: &str) -> String {
    format!(
        "(SELECT *,row_number() OVER (PARTITION BY project_id,trace_id,span_id ORDER BY duration DESC,otlp DESC) AS version FROM spans_v2 WHERE {scope}) WHERE version=1"
    )
}

/// A server or consumer span: a service was called from elsewhere.
pub const ENTERS: &str = "span_kind IN (2,5)";

/// Reads a `START` column.
pub fn started(row: &telemetry::Row, column: &str) -> telemetry::Result<DateTime<Utc>> {
    let nanos = telemetry::unsigned(row, column)?;
    let (seconds, rest) = (nanos / 1_000_000_000, nanos % 1_000_000_000);
    Ok(DateTime::from_timestamp(seconds as i64, rest as u32).unwrap_or_default())
}

/// The columns `read` needs.
pub const COLUMNS: &str = "project_id,trace_id,span_id,parent_span_id,name,duration,recorded_at,start_time_unix_nano,service_name,scope_name,span_kind,status_code";

pub fn read(row: &telemetry::Row) -> telemetry::Result<Span> {
    Ok(Span {
        project_id: row.get("project_id")?,
        trace_id: row.get("trace_id")?,
        span_id: row.get("span_id")?,
        parent_span_id: row.get("parent_span_id")?,
        name: row.get("name")?,
        start_time: started(row, "start_time_unix_nano")?,
        duration: row.get("duration")?,
        recorded_at: display_date(row.get("recorded_at")?),
        span_kind: row.get("span_kind")?,
        status_code: row.get("status_code")?,
        service_name: row.get("service_name")?,
        scope_name: row.get("scope_name")?,
        db_statement: String::new(),
        http_status: String::new(),
        attributes: None,
        attributes_omitted: false,
    })
}

/// Reads a row that `PREVIEW` was selected with too.
pub fn read_with_preview(row: &telemetry::Row) -> telemetry::Result<Span> {
    Ok(Span {
        db_statement: row.get("statement_preview")?,
        http_status: row.get("http_status")?,
        ..read(row)?
    })
}

/// One trace in one project, within the hours around a time. The tables are partitioned by day, so
/// no trace is read without one.
pub struct Lookup<'a> {
    project: &'a str,
    trace: &'a str,
    from: String,
    to: String,
}

impl<'a> Lookup<'a> {
    pub const TEST: &'static str = "project_id=? AND trace_id=? AND recorded_at BETWEEN ? AND ?";

    pub fn around(
        project: &'a str,
        trace: &'a str,
        at: DateTime<Utc>,
        margin: TimeDelta,
    ) -> Result<Self> {
        Ok(Self {
            project,
            trace,
            from: stamp(at.checked_sub_signed(margin).ok_or_else(invalid)?),
            to: stamp(at.checked_add_signed(margin).ok_or_else(invalid)?),
        })
    }

    /// What `TEST` binds.
    pub fn args(&self) -> [&str; 4] {
        [self.project, self.trace, &self.from, &self.to]
    }
}

/// A span with its resource and scope, as OTLP.
pub fn payload(db: &telemetry::Connection, lookup: &Lookup, span: &str) -> Result<Option<Vec<u8>>> {
    let scope = winning(&format!("{} AND span_id=?", Lookup::TEST));
    let payload = db
        .query_row(
            &format!("SELECT otlp FROM {scope}"),
            params_from_iter(lookup.args().into_iter().chain([span])),
            |row| row.get(0),
        )
        .optional()?;
    Ok(payload)
}
