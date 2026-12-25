//! Stored spans as the dashboard gets them, and the SQL that picks the one row of each.

use chrono::{DateTime, TimeDelta, Utc};
#[cfg(feature = "duckdb")]
use duckdb::OptionalExt;
#[cfg(not(feature = "duckdb"))]
use rusqlite::OptionalExtension;
use serde_json::Value;

use super::store::spans::trace_key;
pub use super::store::spans::{END, LIMITS_DAYS, PREVIEW, SETTINGS, START};
use crate::{
    db::telemetry::{self, Inserts, ToSql, params, params_from_iter},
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

/// A span to store as it was sent.
pub struct NewSpan<'a> {
    pub project: &'a str,
    pub trace: &'a str,
    pub id: &'a str,
    pub parent: &'a str,
    pub name: &'a str,
    pub kind: i32,
    pub status_code: i32,
    pub status_message: &'a str,
    pub service: &'a str,
    pub scope_name: &'a str,
    pub scope_version: &'a str,
    /// In nanoseconds since the epoch, as is `end`.
    pub start: u64,
    pub end: u64,
    pub duration: i64,
    pub recorded_at: &'a str,
    pub trace_state: &'a str,
    pub flags: u32,
    pub dropped_attributes: u32,
    pub dropped_events: u32,
    pub dropped_links: u32,
    pub resource_schema_url: &'a str,
    pub scope_schema_url: &'a str,
    pub attributes: Value,
    /// JSON, as are the next three.
    pub resource: &'a str,
    pub scope: &'a str,
    pub events: String,
    pub links: String,
    pub otlp: Vec<u8>,
}

pub fn insert(rows: &Inserts, span: NewSpan) -> telemetry::Result<()> {
    insert_row(
        rows,
        span.project,
        span.trace,
        "span_id,parent_span_id,name,span_kind,status_code,status_message,service_name,scope_name,scope_version,start_time_unix_nano,end_time_unix_nano,duration,recorded_at,trace_state,flags,dropped_attributes_count,dropped_events_count,dropped_links_count,resource_schema_url,scope_schema_url,span_attributes,resource,scope,events,links,otlp",
        params![
            span.id,
            span.parent,
            span.name,
            span.kind,
            span.status_code,
            span.status_message,
            span.service,
            span.scope_name,
            span.scope_version,
            span.start.to_string(),
            span.end.to_string(),
            span.duration,
            span.recorded_at,
            span.trace_state,
            span.flags,
            span.dropped_attributes,
            span.dropped_events,
            span.dropped_links,
            span.resource_schema_url,
            span.scope_schema_url,
            span.attributes,
            span.resource,
            span.scope,
            span.events,
            span.links,
            span.otlp
        ],
    )
}

/// A span to store that an SDK from before OpenTelemetry sent.
pub struct NewNativeSpan<'a> {
    pub project: &'a str,
    pub trace: &'a str,
    pub id: &'a str,
    pub parent: &'a str,
    pub name: &'a str,
    pub kind: i32,
    pub status_code: i32,
    pub service: &'a str,
    /// In nanoseconds since the epoch, as is `end`.
    pub start: u64,
    pub end: u64,
    pub duration: i64,
    pub recorded_at: String,
    pub attributes: Value,
    pub resource: Value,
    /// JSON.
    pub scope: &'a str,
    pub otlp: Vec<u8>,
}

pub fn insert_native(rows: &Inserts, span: NewNativeSpan) -> telemetry::Result<()> {
    insert_row(
        rows,
        span.project,
        span.trace,
        "span_id,parent_span_id,name,span_kind,status_code,service_name,\
    start_time_unix_nano,end_time_unix_nano,duration,recorded_at,span_attributes,resource,scope,otlp",
        params![
            span.id,
            span.parent,
            span.name,
            span.kind,
            span.status_code,
            span.service,
            span.start.to_string(),
            span.end.to_string(),
            span.duration,
            span.recorded_at,
            span.attributes,
            span.resource,
            span.scope,
            span.otlp
        ],
    )
}

/// `columns` and `row` hold what follows the project and the trace.
fn insert_row(
    rows: &Inserts,
    project: &str,
    trace: &str,
    columns: &str,
    row: &[&dyn ToSql],
) -> telemetry::Result<()> {
    let mut all: Vec<&dyn ToSql> = vec![&project, &trace];
    all.extend_from_slice(row);
    let mut columns = format!("project_id,trace_id,{columns}");
    let key = trace_key(project, trace);
    if let Some(key) = &key {
        all.push(key);
        columns += ",trace_key";
    }
    rows.add("spans_v2", &columns, &all)
}
