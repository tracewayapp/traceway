use crate::{
    db::telemetry, models::traceql::SpanRow, repositories::telemetry::otel_span_traceql::Dialect,
};

/// A large sort spills to disk, since memory is limited.
pub const DIALECT: Dialect = Dialect {
    attribute: "span_attributes[?]",
    is_array: "startsWith(span_attributes[?], '[')",
    attribute_key: |key| key.to_owned(),
    start: "start_time_unix_nano",
    columns: "trace_id, span_id, parent_span_id, duration, span_version, resource_pb, scope_pb, span_pb",
    output: "trace_id, span_id, parent_span_id, duration, base64Encode(span_version), base64Encode(resource_pb), base64Encode(scope_pb), base64Encode(span_pb)",
    version: "span_version",
    settings: " SETTINGS max_execution_time=30, timeout_overflow_mode='throw', max_memory_usage=2147483648, max_bytes_before_external_sort=536870912, optimize_read_in_order=1",
};

/// Reads a row of the statement.
pub fn span_row(row: &telemetry::Row) -> telemetry::Result<SpanRow> {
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
