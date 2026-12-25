//! Reads the traces a query needs from the stored spans.

pub mod sql;

use std::collections::HashMap;

use super::{
    Deadline,
    tree::{SpanRow, Trace, TraceRows},
};
use crate::{
    db::telemetry::{self, Connection, params_from_iter},
    error::{Result, internal, validation},
};
use sql::{Arg, DIALECT, Scan};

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
    let (sql, args) = scan.sql(DIALECT);
    let mut statement = db.prepare(&sql).map_err(internal)?;
    let mut rows = statement
        .query(params_from_iter(args.into_iter().map(Arg::boxed)))
        .map_err(internal)?;
    let mut trace = TraceRows::default();
    let mut spans = 0;
    while let Some(row) = rows.next().map_err(internal)? {
        deadline.check()?;
        let row = span_row(row).map_err(internal)?;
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
    }
    finish(trace)
}

#[cfg(not(feature = "pgch"))]
fn span_row(row: &telemetry::Row) -> telemetry::Result<SpanRow> {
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

#[cfg(feature = "pgch")]
fn span_row(row: &telemetry::Row) -> telemetry::Result<SpanRow> {
    use base64::{Engine, engine::general_purpose::STANDARD};
    let bytes = |column: usize| -> telemetry::Result<Vec<u8>> {
        STANDARD
            .decode(row.get::<_, String>(column)?)
            .map_err(|e| rusqlite::Error::ToSqlConversionFailure(e.into()))
    };
    Ok(SpanRow {
        trace_id: row.get(0)?,
        span_id: row.get(1)?,
        parent_span_id: row.get(2)?,
        duration: row.get(3)?,
        version: bytes(4)?,
        payload: assembled(bytes(5)?, bytes(6)?, bytes(7)?),
    })
}

/// The payload of a span whose resource and scope are stored apart. Protobuf reads the fields of a
/// message in any order, so each envelope only needs its nested field added.
#[cfg(any(test, feature = "pgch"))]
fn assembled(resource: Vec<u8>, scope: Vec<u8>, span: Vec<u8>) -> Vec<u8> {
    use prost::encoding::encode_varint;
    // `ResourceSpans.scope_spans` and `ScopeSpans.spans` are both field 2, of a length and bytes.
    const TAG: u8 = 2 << 3 | 2;
    let nest = |mut outer: Vec<u8>, inner: Vec<u8>| {
        outer.push(TAG);
        encode_varint(inner.len() as u64, &mut outer);
        outer.extend(inner);
        outer
    };
    nest(resource, nest(scope, span))
}

#[cfg(test)]
mod tests {
    use opentelemetry_proto::tonic::trace::v1::{ResourceSpans, ScopeSpans, Span};
    use prost::Message;

    use super::assembled;

    #[test]
    fn an_assembled_payload_decodes() {
        let resource = ResourceSpans {
            schema_url: "r".into(),
            ..Default::default()
        };
        let scope = ScopeSpans {
            schema_url: "s".into(),
            ..Default::default()
        };
        let span = Span {
            name: "n".repeat(200),
            ..Default::default()
        };
        let payload = assembled(
            resource.encode_to_vec(),
            scope.encode_to_vec(),
            span.encode_to_vec(),
        );
        let decoded = ResourceSpans::decode(payload.as_slice()).unwrap();
        assert_eq!(decoded.schema_url, "r");
        assert_eq!(decoded.scope_spans[0].schema_url, "s");
        assert_eq!(decoded.scope_spans[0].spans[0].name, span.name);
    }
}
