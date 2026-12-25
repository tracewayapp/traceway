//! The exceptions and messages on the spans of a trace.

use std::collections::HashSet;

use chrono::{DateTime, SecondsFormat, TimeDelta, Utc};

use super::spans::Lookup;
use crate::{
    db::telemetry::{self, params_from_iter},
    error::Result,
    models::trace_node::TraceException,
    time::{date, display_date},
};

/// The messages on these `spans` of a trace, and the first exception.
pub fn on_spans(
    db: &telemetry::Connection,
    project: &str,
    trace: &str,
    at: DateTime<Utc>,
    spans: &HashSet<&str>,
) -> Result<(Vec<TraceException>, Option<TraceException>)> {
    let mut messages = vec![];
    let mut exception = None;
    let lookup = Lookup::around(project, trace, at, TimeDelta::hours(24))?;
    let mut statement = db.prepare(&format!(
        "SELECT * FROM exceptions_v2 WHERE {} ORDER BY recorded_at",
        Lookup::TEST
    ))?;
    let mut rows = statement.query(params_from_iter(lookup.args()))?;
    while let Some(row) = rows.next()? {
        if !spans.contains(row.get::<_, String>("span_id")?.as_str()) {
            continue;
        }
        let mut occurrence = read(row)?;
        if row.get("is_message")? {
            occurrence.id = Some(row.get("id")?);
            occurrence.attributes = Some(row.get("attributes")?);
            messages.push(occurrence);
        } else {
            exception.get_or_insert(occurrence);
        }
    }
    Ok((messages, exception))
}

pub fn read(row: &telemetry::Row) -> telemetry::Result<TraceException> {
    let at = display_date(row.get("recorded_at")?);
    Ok(TraceException {
        exception_hash: row.get("exception_hash")?,
        stack_trace: row.get("stack_trace")?,
        recorded_at: date(&at).map_or(at, |at| at.to_rfc3339_opts(SecondsFormat::Secs, true)),
        id: None,
        attributes: None,
    })
}
