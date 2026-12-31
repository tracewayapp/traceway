//! An `INSERT` of one row, as the repositories write it for every store.

use prost::encoding::{DecodeContext, WireType, decode_key, decode_varint, skip_field};
use rusqlite::Result;

use crate::db::{remote::failure, telemetry::Field};

/// The column of a span as it arrived, which the other stores keep whole and this one in three parts.
const OTLP: &str = "otlp";
const OTLP_PARTS: [&str; 3] = ["resource_pb", "scope_pb", "span_pb"];

pub struct Insert {
    pub table: String,
    pub columns: Vec<String>,
    has_otlp: bool,
}

impl Insert {
    pub fn parse(sql: &str) -> Result<Self> {
        let parsed = sql
            .strip_prefix("INSERT OR REPLACE INTO ")
            .or_else(|| sql.strip_prefix("INSERT INTO "))
            .and_then(|rest| rest.split_once('('))
            .and_then(|(table, rest)| Some((table.trim(), rest.split_once(')')?.0)));
        let (table, columns) = parsed.ok_or_else(|| failure("not an insert of one row"))?;
        let mut columns: Vec<_> = columns.split(',').map(|c| c.trim().to_owned()).collect();
        let has_otlp = columns.last().is_some_and(|column| column == OTLP);
        if has_otlp {
            columns.pop();
            columns.extend(OTLP_PARTS.map(String::from));
        }
        Ok(Self {
            table: table.into(),
            columns,
            has_otlp,
        })
    }

    /// The statement that takes such rows.
    pub fn sql(&self) -> String {
        let columns = self.columns.join(",");
        format!("INSERT INTO {}({columns}) FORMAT Native", self.table)
    }

    /// Splits the values of a row behind the first `common` ones, and the span that makes three more.
    pub fn row<'a, 'b>(&self, common: usize, values: &'a [Field<'b>]) -> Result<Row<'a, 'b>> {
        let (first, otlp) = match values.split_last() {
            Some((otlp, first)) if self.has_otlp => (first, Some(otlp)),
            _ => (values, None),
        };
        let others = if self.has_otlp { OTLP_PARTS.len() } else { 0 };
        if self.columns.len() != common + first.len() + others {
            return Err(failure(format!("bad column count for {}", self.table)));
        }
        Ok(Row { first, otlp })
    }
}

pub struct Row<'a, 'b> {
    pub first: &'a [Field<'b>],
    pub otlp: Option<&'a Field<'b>>,
}

/// The resource, the scope and the span of a stored span.
pub fn otlp_parts(otlp: &[u8]) -> Result<[Vec<u8>; 3]> {
    let (resource, scope) = without_child(otlp)?;
    let scope = scope.ok_or_else(|| failure("missing scope"))?;
    let (scope, span) = without_child(scope)?;
    let span = span.ok_or_else(|| failure("missing span"))?;
    Ok([resource, scope, span.to_vec()])
}

/// A resource without its scope or a scope without its span, and what it is without. Both are in the
/// field 2 of the message around them.
fn without_child(message: &[u8]) -> Result<(Vec<u8>, Option<&[u8]>)> {
    let (mut kept, mut child) = (Vec::with_capacity(message.len()), None);
    let mut rest = message;
    while !rest.is_empty() {
        let field = rest;
        let (number, wire_type) = decode_key(&mut rest).map_err(failure)?;
        if (number, wire_type) == (2, WireType::LengthDelimited) {
            let length = decode_varint(&mut rest).map_err(failure)?;
            let (value, after) = usize::try_from(length)
                .ok()
                .and_then(|length| rest.split_at_checked(length))
                .ok_or_else(|| failure("a span that ends early"))?;
            (child, rest) = (Some(value), after);
        } else {
            skip_field(wire_type, number, &mut rest, DecodeContext::default()).map_err(failure)?;
            kept.extend_from_slice(&field[..field.len() - rest.len()]);
        }
    }
    Ok((kept, child))
}

#[cfg(test)]
mod tests {
    use opentelemetry_proto::tonic::{
        common::v1::InstrumentationScope,
        resource::v1::Resource,
        trace::v1::{ResourceSpans, ScopeSpans, Span},
    };
    use prost::Message;

    use super::*;

    #[test]
    fn a_statement_names_its_columns() {
        let insert =
            Insert::parse("INSERT OR REPLACE INTO sessions(id, ended_at) VALUES(?,?)").unwrap();
        assert_eq!(insert.table, "sessions");
        assert_eq!(
            insert.sql(),
            "INSERT INTO sessions(id,ended_at) FORMAT Native"
        );
        assert!(Insert::parse("UPDATE spans_v2 SET a=?").is_err());
    }

    #[test]
    fn a_row_needs_a_value_for_each_column() {
        let insert = Insert::parse("INSERT INTO spans_v2(a,b) VALUES(?,?)").unwrap();
        assert!(insert.row(0, &[Field::Null]).is_err());
        assert!(insert.row(0, &[Field::Null; 2]).is_ok());
    }

    #[test]
    fn a_span_is_stored_in_three_parts() {
        let insert = Insert::parse("INSERT INTO spans_v2(name,otlp) VALUES(?,?)").unwrap();
        assert_eq!(
            insert.columns,
            ["name", "resource_pb", "scope_pb", "span_pb"]
        );
        assert!(insert.row(0, &[Field::Null]).is_err());
        assert_eq!(insert.row(0, &[Field::Null; 2]).unwrap().first.len(), 1);
        let span = Span {
            trace_id: vec![7; 16],
            name: "GET /".into(),
            start_time_unix_nano: u64::MAX,
            ..Default::default()
        };
        let mut scope = ScopeSpans {
            scope: Some(InstrumentationScope {
                name: "library".into(),
                ..Default::default()
            }),
            schema_url: "https://scope".into(),
            spans: vec![],
        };
        let mut resource = ResourceSpans {
            resource: Some(Resource {
                dropped_attributes_count: 3,
                ..Default::default()
            }),
            schema_url: "https://resource".into(),
            scope_spans: vec![],
        };
        let parts = [
            resource.encode_to_vec(),
            scope.encode_to_vec(),
            span.encode_to_vec(),
        ];
        scope.spans.push(span);
        resource.scope_spans.push(scope);
        let otlp = resource.encode_to_vec();
        assert_eq!(otlp_parts(&otlp).unwrap(), parts);
        assert!(otlp_parts(&otlp[..otlp.len() - 30]).is_err());
    }
}
