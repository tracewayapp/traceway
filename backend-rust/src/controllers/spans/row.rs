//! Stored spans as the dashboard gets them, and the SQL that picks the one row of each.

use chrono::{DateTime, Utc};
use serde::{Serialize, Serializer};
use serde_json::value::RawValue;

use crate::{
    db::telemetry,
    time::{display_date, stamp},
};

/// The spans of `scope`, a test of `spans_v2`. A retried or split upload stores a span more than
/// once; of those the longest counts.
pub fn winning(scope: &str) -> String {
    format!(
        "(SELECT *,row_number() OVER (PARTITION BY project_id,trace_id,span_id ORDER BY duration DESC,otlp DESC) AS version FROM spans_v2 WHERE {scope}) WHERE version=1"
    )
}

/// The exact start of a stored span: ClickHouse keeps `recorded_at` in whole seconds.
pub const START: &str = if cfg!(any(feature = "pgch", feature = "duckdb")) {
    "start_time_unix_nano"
} else {
    "CAST(start_time_unix_nano AS INTEGER)"
};

/// Reads a `START` column.
pub fn started(row: &telemetry::Row, column: &str) -> telemetry::Result<DateTime<Utc>> {
    #[cfg(feature = "duckdb")]
    let nanos = row.get::<_, u64>(column)?;
    #[cfg(not(feature = "duckdb"))]
    let nanos = match row.get::<_, rusqlite::types::Value>(column)? {
        rusqlite::types::Value::Text(text) => text.parse().unwrap_or_default(),
        rusqlite::types::Value::Integer(number) => number.max(0) as u64,
        rusqlite::types::Value::Real(number) => number as u64,
        _ => 0,
    };
    let (seconds, rest) = (nanos / 1_000_000_000, nanos % 1_000_000_000);
    Ok(DateTime::from_timestamp(seconds as i64, rest as u32).unwrap_or_default())
}

/// A span in a list or a trace. Its attributes come from a second read, if at all.
#[derive(Debug, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct SpanRow {
    pub project_id: String,
    pub trace_id: String,
    pub span_id: String,
    #[serde(skip_serializing_if = "String::is_empty")]
    pub parent_span_id: String,
    pub name: String,
    #[serde(serialize_with = "exact")]
    pub start_time: DateTime<Utc>,
    pub duration: i64,
    pub recorded_at: String,
    #[serde(skip_serializing_if = "is_zero")]
    pub span_kind: i32,
    #[serde(skip_serializing_if = "is_zero")]
    pub status_code: i32,
    #[serde(skip_serializing_if = "String::is_empty")]
    pub service_name: String,
    #[serde(skip_serializing_if = "String::is_empty")]
    pub scope_name: String,
    #[serde(skip_serializing_if = "String::is_empty")]
    pub db_statement: String,
    #[serde(skip_serializing_if = "String::is_empty")]
    pub http_status: String,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub attributes: Option<Box<RawValue>>,
    #[serde(skip_serializing_if = "std::ops::Not::not")]
    pub attributes_omitted: bool,
}

impl SpanRow {
    /// The columns `read` needs.
    pub const COLUMNS: &str = "project_id,trace_id,span_id,parent_span_id,name,duration,recorded_at,start_time_unix_nano,service_name,scope_name,span_kind,status_code";

    pub fn read(row: &telemetry::Row) -> telemetry::Result<Self> {
        Ok(Self {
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
    pub fn read_with_preview(row: &telemetry::Row) -> telemetry::Result<Self> {
        Ok(Self {
            db_statement: row.get("statement_preview")?,
            http_status: row.get("http_status")?,
            ..Self::read(row)?
        })
    }
}

/// The start of a span's database statement and its HTTP status.
pub const PREVIEW: &str = if cfg!(feature = "pgch") {
    "substringUTF8(if(span_attributes['db.query.text']!='',span_attributes['db.query.text'],span_attributes['db.statement']),1,240) AS statement_preview,\
substringUTF8(if(span_attributes['http.response.status_code']!='',span_attributes['http.response.status_code'],span_attributes['http.status_code']),1,8) AS http_status"
} else if cfg!(feature = "duckdb") {
    r#"substr(coalesce(json_extract_string(span_attributes,'$."db.query.text"'),json_extract_string(span_attributes,'$."db.statement"'),''),1,240) AS statement_preview,
substr(coalesce(nullif(json_extract_string(span_attributes,'$."http.response.status_code"'),''),json_extract_string(span_attributes,'$."http.status_code"'),''),1,8) AS http_status"#
} else {
    r#"substr(coalesce(json_extract(span_attributes,'$."db.query.text"'),json_extract(span_attributes,'$."db.statement"'),''),1,240) AS statement_preview,
substr(coalesce(nullif(json_extract(span_attributes,'$."http.response.status_code"'),''),json_extract(span_attributes,'$."http.status_code"'),''),1,8) AS http_status"#
};

fn exact<S: Serializer>(at: &DateTime<Utc>, serializer: S) -> Result<S::Ok, S::Error> {
    serializer.serialize_str(&display_date(stamp(*at)))
}

fn is_zero(number: &i32) -> bool {
    *number == 0
}
