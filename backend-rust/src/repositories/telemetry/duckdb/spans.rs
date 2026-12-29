//! SQL on spans.

/// The exact start of a stored span: ClickHouse keeps `recorded_at` in whole seconds.
pub const START: &str = "start_time_unix_nano";

/// The exact end of a stored span, like `START`.
pub const END: &str = "end_time_unix_nano";

/// What one read may hold in ClickHouse's memory.
pub const SETTINGS: &str = "";

/// The start of a span's database statement and its HTTP status.
pub const PREVIEW: &str = r#"substr(coalesce(json_extract_string(span_attributes,'$."db.query.text"'),json_extract_string(span_attributes,'$."db.statement"'),''),1,240) AS statement_preview,
substr(coalesce(nullif(json_extract_string(span_attributes,'$."http.response.status_code"'),''),json_extract_string(span_attributes,'$."http.status_code"'),''),1,8) AS http_status"#;

/// One column to find the spans of a trace by, which only DuckDB has.
pub fn trace_key(project: &str, trace: impl FnOnce() -> String) -> Option<String> {
    Some(format!("{project}:{}", trace()))
}

/// Whether one insert takes the spans of only so many days.
pub const LIMITS_DAYS: bool = false;
