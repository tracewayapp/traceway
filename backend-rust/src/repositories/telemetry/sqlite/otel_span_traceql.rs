pub use crate::repositories::telemetry::embedded::otel_span_traceql::*;
use crate::repositories::telemetry::otel_span_traceql::Dialect;

pub const DIALECT: Dialect = Dialect {
    attribute: "json_extract(span_attributes, ?)",
    is_array: "substr(json_extract(span_attributes, ?), 1, 1) = '['",
    attribute_key: |key| format!("$.{}", serde_json::json!(key)),
    start: "CAST(start_time_unix_nano AS INTEGER)",
    columns: "trace_id, span_id, parent_span_id, duration, otlp",
    output: "trace_id, span_id, parent_span_id, duration, otlp",
    version: "otlp",
    settings: "",
};

#[cfg(test)]
mod tests {
    use chrono::{DateTime, TimeDelta};
    use uuid::Uuid;

    use crate::{
        models::traceql::{Column, Comparison, Operand, Predicate, Scan},
        repositories::telemetry::otel_span_traceql::{Arg, statement},
    };

    #[test]
    fn the_statement_for_whole_traces() {
        let after = DateTime::from_timestamp(1_700_000_000, 500).unwrap();
        let kind = Predicate::Compare(Column::Kind, Comparison::Equal, Operand::Integer(2));
        let scan = Scan {
            project: Uuid::nil(),
            after,
            until: after + TimeDelta::minutes(1),
            predicate: kind,
            whole_traces: true,
        };
        let (sql, args) = statement(&scan);
        let range = "project_id=? AND recorded_at>=? AND recorded_at<=? AND CAST(start_time_unix_nano AS INTEGER) >= ? AND CAST(start_time_unix_nano AS INTEGER) <= ?";
        assert_eq!(
            sql,
            format!(
                "SELECT trace_id, span_id, parent_span_id, duration, otlp FROM spans_v2 WHERE {range} AND trace_id IN (SELECT trace_id FROM spans_v2 WHERE {range} AND span_kind = ?) ORDER BY trace_id"
            )
        );
        let text = |text: &str| Arg::Text(text.into());
        assert_eq!(
            args,
            [
                text("00000000-0000-0000-0000-000000000000"),
                text("2023-11-13T22:13:20.000000000Z"),
                text("2023-11-15T22:14:21.000000000Z"),
                Arg::Integer(1_699_913_600_000_000_500),
                Arg::Integer(1_700_086_460_000_000_500),
                text("00000000-0000-0000-0000-000000000000"),
                text("2023-11-14T22:13:20.000000000Z"),
                text("2023-11-14T22:14:21.000000000Z"),
                Arg::Integer(1_700_000_000_000_000_500),
                Arg::Integer(1_700_000_060_000_000_500),
                Arg::Integer(2),
            ]
        );
    }
}
