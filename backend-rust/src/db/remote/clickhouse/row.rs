//! An `INSERT` of one row, as the repositories write it for every store.

use opentelemetry_proto::tonic::trace::v1::ResourceSpans;
use prost::Message;
use rusqlite::{
    Result,
    types::{ToSqlOutput, Value, ValueRef},
};

use crate::db::remote::{failure, statement::borrowed};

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

    /// A value for each column, from the arguments of the statement.
    pub fn row<'a>(&self, mut values: Vec<ToSqlOutput<'a>>) -> Result<Vec<ToSqlOutput<'a>>> {
        if self.has_otlp {
            let otlp = values.pop();
            let Some(ValueRef::Blob(otlp)) = otlp.as_ref().map(borrowed).transpose()? else {
                return Err(failure("missing OTLP bytes"));
            };
            let parts = otlp_parts(otlp)?.map(Value::Blob);
            values.extend(parts.map(ToSqlOutput::Owned));
        }
        if self.columns.len() != values.len() {
            return Err(failure(format!("bad column count for {}", self.table)));
        }
        Ok(values)
    }
}

/// The resource, the scope and the span of a stored span.
fn otlp_parts(otlp: &[u8]) -> Result<[Vec<u8>; 3]> {
    let mut resource = ResourceSpans::decode(otlp).map_err(failure)?;
    let scope = resource.scope_spans.pop();
    let mut scope = scope.ok_or_else(|| failure("missing scope"))?;
    let span = scope.spans.pop().ok_or_else(|| failure("missing span"))?;
    Ok([
        resource.encode_to_vec(),
        scope.encode_to_vec(),
        span.encode_to_vec(),
    ])
}

#[cfg(test)]
mod tests {
    use super::*;

    const NULL: ToSqlOutput = ToSqlOutput::Owned(Value::Null);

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
        assert!(insert.row(vec![NULL]).is_err());
        assert!(insert.row(vec![NULL, NULL]).is_ok());
    }

    #[test]
    fn a_span_is_stored_in_three_parts() {
        let insert = Insert::parse("INSERT INTO spans_v2(name,otlp) VALUES(?,?)").unwrap();
        assert_eq!(
            insert.columns,
            ["name", "resource_pb", "scope_pb", "span_pb"]
        );
        assert!(insert.row(vec![NULL, NULL]).is_err());
        let otlp = ResourceSpans {
            scope_spans: vec![opentelemetry_proto::tonic::trace::v1::ScopeSpans {
                spans: vec![Default::default()],
                ..Default::default()
            }],
            ..Default::default()
        };
        let row = insert.row(vec![
            NULL,
            ToSqlOutput::Owned(Value::Blob(otlp.encode_to_vec())),
        ]);
        assert_eq!(row.unwrap().len(), 4);
    }
}
