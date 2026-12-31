use crate::{db::telemetry, models::traceql::SpanRow};

/// Reads a row of the statement.
pub fn span_row(row: &telemetry::Row) -> telemetry::Result<SpanRow> {
    let payload: Option<Vec<u8>> = row.get(4)?;
    let payload = payload.unwrap_or_default();
    Ok(SpanRow {
        trace_id: row.get(0)?,
        span_id: row.get(1)?,
        parent_span_id: row.get(2)?,
        duration: row.get(3)?,
        version: payload.clone(),
        payload,
    })
}
