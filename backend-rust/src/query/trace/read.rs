//! Reads the traces a query needs from the stored spans.

use std::collections::HashMap;

use super::{
    Deadline,
    tree::{Trace, TraceRows},
};
use crate::{
    db::telemetry::Connection,
    error::{Result, validation},
    models::traceql::Scan,
    repositories::telemetry::otel_span_traceql,
};

const MAX_SPANS: usize = 5_000_000;
const MAX_TRACE_SPANS: usize = 100_000;
const MAX_TRACE_BYTES: usize = 64 << 20;

/// Reads the spans of a scan and hands them on a trace at a time. Of a trace only the spans with
/// the tags count.
pub fn traces(
    db: &Connection,
    deadline: Deadline,
    scan: &Scan,
    tags: &HashMap<String, String>,
    mut observe: impl FnMut(&Trace) -> Result<()>,
) -> Result<()> {
    let mut finish = |rows: TraceRows| {
        let trace = rows.into_trace(deadline, tags)?;
        if trace.spans.is_empty() {
            return Ok(());
        }
        observe(&trace)
    };
    let mut trace = TraceRows::default();
    let mut spans = 0;
    otel_span_traceql::spans(
        db,
        scan,
        || deadline.check(),
        |row| {
            spans += 1;
            if spans > MAX_SPANS {
                return Err(validation(&format!(
                    "the query read more than {MAX_SPANS} spans; shorten the range or add span filters"
                )));
            }
            if trace.id != row.trace_id {
                let next = TraceRows::new(row.trace_id.clone());
                finish(std::mem::replace(&mut trace, next))?;
            }
            trace.add(row);
            if trace.len() > MAX_TRACE_SPANS || trace.bytes > MAX_TRACE_BYTES {
                return Err(validation(&format!(
                    "a trace exceeds the query limit of {MAX_TRACE_SPANS} spans or {MAX_TRACE_BYTES} bytes"
                )));
            }
            Ok(())
        },
    )?;
    finish(trace)
}
