//! Stored spans as the dashboard gets them, and the SQL that picks the one row of each.

use std::collections::BTreeMap;

use chrono::{DateTime, TimeDelta, Utc};
#[cfg(feature = "duckdb")]
use duckdb::OptionalExt;
#[cfg(not(feature = "duckdb"))]
use rusqlite::OptionalExtension;

use super::store::spans::trace_key;
pub use super::store::spans::{END, LIMITS_DAYS, PREVIEW, SETTINGS, START};
use crate::{
    db::telemetry::{self, Common, Field, Inserts, Map, Otlp, params_from_iter},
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

/// What made spans: a library in a program.
pub struct Tracer<'a> {
    pub project: &'a str,
    pub service: &'a str,
    pub resource_schema_url: &'a str,
    /// JSON, as is `scope`.
    pub resource: &'a str,
    pub scope_schema_url: &'a str,
    pub scope_name: &'a str,
    pub scope_version: &'a str,
    pub scope: &'a str,
}

impl<'a> From<Tracer<'a>> for Common<'a> {
    fn from(tracer: Tracer<'a>) -> Self {
        Self::new(vec![
            Field::Text(tracer.project),
            Field::Text(tracer.service),
            Field::Text(tracer.resource_schema_url),
            Field::Text(tracer.resource),
            Field::Text(tracer.scope_schema_url),
            Field::Text(tracer.scope_name),
            Field::Text(tracer.scope_version),
            Field::Text(tracer.scope),
        ])
    }
}

/// A span to store as it was sent.
pub struct NewSpan<'a> {
    pub trace: &'a [u8],
    pub id: &'a [u8],
    pub parent: &'a [u8],
    pub name: &'a str,
    pub kind: i32,
    pub status_code: i32,
    pub status_message: &'a str,
    /// In nanoseconds since the epoch, as is `end`.
    pub start: u64,
    pub end: u64,
    pub duration: i64,
    /// In nanoseconds as well.
    pub recorded_at: i64,
    pub trace_state: &'a str,
    pub flags: u32,
    pub dropped_attributes: u32,
    pub dropped_events: u32,
    pub dropped_links: u32,
    pub attributes: &'a Map<'a>,
    /// JSON, as are the links.
    pub events: &'a str,
    pub links: &'a str,
    pub otlp: &'a Otlp<'a>,
}

/// Stores a span of `project` that `tracer` made.
pub fn insert(
    rows: &Inserts,
    project: &str,
    tracer: &Common,
    span: NewSpan,
) -> telemetry::Result<()> {
    const COLUMNS: &str = "project_id,service_name,resource_schema_url,resource,scope_schema_url,scope_name,scope_version,scope,trace_id,span_id,parent_span_id,name,span_kind,status_code,status_message,start_time_unix_nano,end_time_unix_nano,duration,recorded_at,trace_state,flags,dropped_attributes_count,dropped_events_count,dropped_links_count,span_attributes,events,links,otlp";
    let row = [
        Field::Hex(span.trace),
        Field::Hex(span.id),
        Field::Hex(span.parent),
        Field::Text(span.name),
        Field::Integer(span.kind.into()),
        Field::Integer(span.status_code.into()),
        Field::Text(span.status_message),
        Field::Unsigned(span.start),
        Field::Unsigned(span.end),
        Field::Integer(span.duration),
        Field::Time(span.recorded_at),
        Field::Text(span.trace_state),
        Field::Integer(span.flags.into()),
        Field::Integer(span.dropped_attributes.into()),
        Field::Integer(span.dropped_events.into()),
        Field::Integer(span.dropped_links.into()),
        Field::Map(span.attributes),
        Field::Text(span.events),
        Field::Text(span.links),
        Field::Otlp(span.otlp),
    ];
    let key = trace_key(project, || hex::encode(span.trace));
    insert_row(rows, COLUMNS, Some(tracer), &row, key)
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
    pub attributes: &'a BTreeMap<String, String>,
    /// JSON, as is `scope`.
    pub resource: String,
    pub scope: &'a str,
    pub otlp: Vec<u8>,
}

pub fn insert_native(rows: &Inserts, span: NewNativeSpan) -> telemetry::Result<()> {
    const COLUMNS: &str = "project_id,trace_id,span_id,parent_span_id,name,span_kind,status_code,service_name,start_time_unix_nano,end_time_unix_nano,duration,recorded_at,span_attributes,resource,scope,otlp";
    let row = [
        Field::Text(span.project),
        Field::Text(span.trace),
        Field::Text(span.id),
        Field::Text(span.parent),
        Field::Text(span.name),
        Field::Integer(span.kind.into()),
        Field::Integer(span.status_code.into()),
        Field::Text(span.service),
        Field::Unsigned(span.start),
        Field::Unsigned(span.end),
        Field::Integer(span.duration),
        Field::Text(&span.recorded_at),
        Field::Map(&Map::from(span.attributes)),
        Field::Text(&span.resource),
        Field::Text(span.scope),
        Field::Bytes(&span.otlp),
    ];
    let key = trace_key(span.project, || span.trace.into());
    insert_row(rows, COLUMNS, None, &row, key)
}

fn insert_row(
    rows: &Inserts,
    columns: &str,
    tracer: Option<&Common>,
    row: &[Field],
    trace_key: Option<String>,
) -> telemetry::Result<()> {
    let insert = |columns: &str, row: &[Field]| match tracer {
        Some(tracer) => rows.add_among("spans_v2", columns, tracer, row),
        None => rows.add_fields("spans_v2", columns, row),
    };
    let Some(key) = trace_key else {
        return insert(columns, row);
    };
    let row = [row, &[Field::Text(&key)]].concat();
    insert(&format!("{columns},trace_key"), &row)
}
